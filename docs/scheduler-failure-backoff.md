# 定时任务失败退避与自动停用（P0-2）

> 2026-11-16。范围：用户定时任务（`ScheduleStore` / `ScheduleLoop` / `ScheduleRunner`），
> 不含基础设施任务 `ScheduledTasks`。目标是把“失败后按原 cron 无限重跑”改为
> **有界退避 + 连续失败自动停用 + 显式恢复 + automation session 归档**。

## 1. 为什么改

原实现无论任务成功或失败，都在 `finish` 里排下一次 cron：

- 模型/行情/网络持续故障时，任务每个周期都重新消耗一次完整执行预算；
- 失败没有上限，也没有“已停用”状态，只能靠人工盯 `lastError`；
- 删除任务只删 `schedule` 行，`schedule-<id>` 会话留在普通历史里，
  时间久了就是一堆无人认领的 automation 会话。

## 2. 数据模型

新增 `failure_count INTEGER NOT NULL DEFAULT 0`：

| 库 | 迁移 |
|---|---|
| 账户 SQLite | `db/schema/account/V608__schedule_failure.sql` |
| cloud PostgreSQL | `db/schema/cloud/V17__schedule_failure.sql` |

`Schedule` record 末尾增加 `int failureCount`；`describe` 输出：

```json
{"failureCount": 3, "autoDisabled": true, "paused": true, "nextFireAt": null}
```

- `failureCount` = **当前连续失败次数**，成功即清零；
- `autoDisabled` 是派生值：`paused && failureCount >= 3`，不是独立列；
- 手动暂停不增加计数；手动恢复清零计数。

## 3. 状态转移

`ScheduleStore.MAX_CONSECUTIVE_FAILURES = 3`，`retryAt(n, now)`：

| 事件 | failureCount | next_fire_at | paused |
|---|---:|---|---|
| 成功/条件跳过 | 0 | 下一次 cron | 保持原值（通常 false） |
| 第 1 次失败 | 1 | `now + 5s` | false |
| 第 2 次失败 | 2 | `now + 10s` | false |
| 第 3 次失败 | 3 | 0 | **true（自动停用）** |
| 显式 resume | 0 | 下一次 cron | false |

`retryAt` 同时有 `MAX_BACKOFF_MS = 300_000` 上限，为将来提高失败上限留空间；
当前上限 3 时不会触及 5 分钟。

关键点：**计数递增、自动暂停、next=0 在同一条 UPDATE 里完成**。不拆成
“先加计数、再判断是否暂停”两次写，避免进程在两次写之间崩溃留下
“计数到了但还在跑”的半状态。

## 4. 覆盖的失败路径

所有路径都调用同一个 `finish(account, id, next, ok, error)`：

1. **正常执行失败**（`ScheduleRunner`）：`next = retryAt(n+1, now)`；
2. **触发前/触发中抛异常**（`ScheduleLoop` catch）：同样按失败计数退避；
3. **心跳超时的僵尸运行**（`reclaimZombieRuns`）：用 `finish(..., false, "运行中断（心跳超时）")`
   记一次失败，而不是仅仅 `setPaused(false)` 重排；
4. **成功**：`finish(..., true, null)` 清零计数。

云实现 `PostgresScheduleStore.finish` 使用同一套 `CASE WHEN` 语义；本地与 cloud
的差别只在 SQL 方言。

## 5. 显式恢复

新增：

```http
POST /api/schedules/{id}/resume
```

- 200 `{"resumed":true}`：按当前 cron 重新排期，`failure_count` 清零；
- 404 `{"resumed":false}`：任务不存在 / cron 无法解析。

不新增工具调用：自动停用的任务不应由模型自行“悄悄恢复”，必须由用户/运维显式恢复。
暂停/停用状态仍通过 `GET /api/schedules` 的 `paused`、`failureCount`、`autoDisabled`
可见。

## 6. automation session 归档

- 定时任务固定使用 `schedule-<scheduleId>` 作为会话 id
  （`ScheduleRunner.sessionId()`，生成与归档共用同一规则）；
- `ScheduleService.cancel` 删除任务成功后，若会话存在则只把 `visible` 置 false，
  **不物理删除**消息/事件；历史仍可按归档语义审计；
- 归档失败只记 warn，不回滚任务删除：任务已删除但会话暂时可见，比“任务没删掉”
  更容易修复；
- 恢复任务不会自动恢复旧会话：新任务 id 不同，旧会话属于旧任务的历史。

这里没有引入 `session_type` 列；`schedule-` 前缀是当前唯一归属标识。若后续需要
按类型筛选/统计，再迁移 `session_meta`，不在本次范围。

## 7. 测试

- `ScheduleStoreTest.failureBackoffAndAutoDisable`：1/2 次失败退避、第 3 次自动停用、
  `due` 不再返回、`setPaused(false)` 清零；
- `ScheduleStoreTest.retryBackoffIsBounded`：5s / 10s / 0 / 越界 0；
- `ScheduleServiceTest.cancelArchivesAutomationSessionAndResumeResetsFailures`：
  删除任务后会话仍在但不可见，消息保留；
- `ScheduleServiceTest.resumeClearsFailureCount`：恢复清零；
- `CloudStorageAdaptersTest.scheduleFailuresBackOffAndAutoDisable`：cloud PostgreSQL 的
  计数、自动停用、恢复清零；
- `AccountSchemaMigrationTest`：V608 计入迁移账本。

全量：Agent **2062 passed / 0 failed / 3 skipped**；路由 **145**（新增 resume）。

## 8. 非目标 / 已知限制

- 不按错误类型区分永久/瞬时失败（401、参数错误也会走 3 次退避）；
- 不做指数退避；3 次上限下 5s/10s 足够覆盖瞬时抖动；
- 任务删除时若会话正在运行，仍会先归档（不等待运行结束）；运行中的事件写入
  可能继续追加到已归档会话，由后续清理任务处理；
- 没有前端调度管理页；resume 目前是 API 能力。
