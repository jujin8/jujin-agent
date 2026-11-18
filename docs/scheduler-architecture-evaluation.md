# Scheduler 架构评估：嵌入、选主，还是独立服务？

> 2026-11-16。2026-11-18 更新：Phase 2 已落地（自动选主 + 任务级锁），
> 见 §6；§1 的"手动开关"描述保留为落地前事实。
>
> 结论先行：**当前不建议把 scheduler 拆成独立网络服务。**
> 最合理的是把基础设施调度做成 **Agent 内嵌 + 数据库租约选主**；当前
> `AGENT_SCHEDULER_ENABLED` 只是短期手动开关，不是长期高可用方案。
> 只有任务数量/隔离需求真正增长时，才拆独立 scheduler worker。

## 1. 当前事实

jujin 现在有两套调度，语义不同：

| 调度 | 实现 | 多副本行为 |
|---|---|---|
| 用户定时任务 | `ScheduleLoop` + `ScheduleStore` | 到期任务用 `next_fire_at` CAS + lease 认领；多副本安全 |
| 基础设施任务 | `ScheduleManager` + `ScheduledTasks` | 每个 Agent 进程各起一套；没有选主 |
| 会话归档 | `CloudSessionArchiver` | 已有 `cloud_archive_lease` 选主，可作为参考 |

基础设施任务包括：

```text
collect / watch / weekly-collect / batch / reflect / cleanup / content-audit
```

`ScheduleManager` 是进程内 `ScheduledExecutorService`：

- cron 到点后在虚拟线程执行；
- `TaskProgress` 和 `lastRan/lastOk` 都是**进程内状态**；
- 没有跨进程 run 记录，也没有跨进程互斥；
- 失败只记日志并重新排期，不持久化失败/重试账本。

目前多副本用：

```bash
# 一个主副本
AGENT_SCHEDULER_ENABLED=true
# 其他副本
AGENT_SCHEDULER_ENABLED=false
```

这能避免重复执行，但需要部署时人工指定主副本；主副本挂掉后不会自动切换。

## 2. 常见架构与适配度

| 方案 | 机制 | 优点 | 缺点 | 对 jujin 的适配 |
|---|---|---|---|---|
| A. 每实例内嵌（现状） | 每个 Agent 自己 cron | 最简单、无额外部署 | 多副本重复执行；需要手动关 | 单机/本地可用，多副本不可接受 |
| B. 内嵌 + 选主租约 | 所有副本启动，抢 DB 租约，只有 leader 注册任务 | 无新服务；自动故障切换；复用现有 DB/代码 | 需要租约、任务锁和 run 记录；leader 失效窗口 | **当前最优** |
| C. 独立 scheduler 进程 | 单独 `jujin-agent-scheduler`，通过 HTTP/内部 API 触发任务 | 调度与 Serving 解耦；可独立扩缩/观测 | 新进程/配置/鉴权/健康检查；任务代码或 API 边界要重做 | 任务量/隔离需求增长后再做 |
| D. 外部调度器 | K8s CronJob、systemd timer、Airflow 等 | 平台负责重试/历史/并发策略；应用无调度代码 | 依赖基础设施；本地/非 K8s 不可用；观测分散 | 有 K8s/编排平台时优先于自研 |
| E. 分布式任务框架 | Quartz clustered、Temporal、XXL-JOB | 成熟的重试/分片/UI/多租户 | 引入重型依赖与运维；本项目 7 个固定任务不值得 | 不建议 |

这不是“独立服务一定更高级”的问题：**scheduler 的边界应该跟任务的所有权走**。
这些任务要读本地行情文件、账户库、量化因子、报告对象存储，还要用 Agent 的
`Container` 和领域服务；把它们搬到另一个 JVM，无法只靠一个 HTTP URL 干净解耦。

## 3. 推荐方案：内嵌 scheduler + DB 选主

### 3.1 组件

```text
Agent A ─┐
         ├─ SchedulerCoordinator ── cloud_scheduler_lease
Agent B ─┘          │
                    ├─ leader: ScheduleManager.start()
                    └─ standby: 不注册/不启动，定期尝试接管
```

新增端口（storage/cloud 实现）：

```java
interface SchedulerLeasePort {
    boolean tryAcquire(String owner, long ttlMs);
    boolean renew(String owner, long ttlMs);
    void release(String owner);
    Optional<String> owner();
}
```

本地 profile 可以用文件锁/单进程 no-op；cloud 用 PostgreSQL 单行表：

```sql
CREATE TABLE cloud_scheduler_lease (
  lease_id   TEXT PRIMARY KEY,
  owner      TEXT NOT NULL,
  expires_at BIGINT NOT NULL
);
```

CAS 语义与 `cloud_archive_lease` 一致：

```sql
INSERT ... ON CONFLICT (lease_id) DO UPDATE
SET owner = ?, expires_at = ?
WHERE cloud_scheduler_lease.expires_at <= ? OR owner = ?
```

### 3.2 启动与接管

`RuntimeWiring` 不再直接 `mgr.start()`：

1. 每个副本创建 `SchedulerCoordinator`；
2. 尝试 `tryAcquire(owner, 30s)`；
3. 拿到 leader：
   - 注册 7 个任务并 `start()`；
   - 独立线程每 10s `renew`；
   - 续租失败：停止接受新触发（不强行杀正在跑的任务），记录告警；
4. 没拿到 leader：
   - 不注册/不启动任务；
   - 每 30s 尝试接管；
5. 进程关闭 `release`；不依赖“优雅关闭”作为正确性保证，租约过期也可接管。

`AGENT_SCHEDULER_ENABLED` 保留为**运维强制开关**：

```text
auto（默认）  → 自动选主
false         → 本副本永不成为 leader（灰度/隔离）
true/force    → 测试时强制尝试，但不能绕过 DB 租约（避免双主）
```

建议最终把三种模式收敛成 `AGENT_SCHEDULER_INFRASTRUCTURE_MODE=auto|off|force`，
当前布尔开关先保留兼容。

### 3.3 任务级互斥，不能只靠 leader 租约

单 leader 租约有一个固有窗口：

```text
leader 租约过期（网络分区/长 GC）
  → 新 leader 接管
  → 旧 leader 的 collect 进程还在跑
  → 同一个任务可能被执行两次
```

所以不能只做“leader 选主”，还要有**任务级 run 锁**：

```sql
CREATE TABLE cloud_scheduler_run (
  job       TEXT NOT NULL,
  run_id    TEXT NOT NULL,
  owner     TEXT NOT NULL,
  started_at BIGINT NOT NULL,
  finished_at BIGINT,
  status    TEXT NOT NULL,
  error     TEXT,
  PRIMARY KEY (job, run_id)
);
```

执行前：

```text
INSERT job lock (job, owner, expires_at)
  → 成功才执行
  → 失败说明另一副本正在跑，本轮跳过
执行中独立线程续租
完成/异常释放
```

不是所有任务都能安全重入：`collect`、`batch`、`cleanup` 可能有部分写，
必须用任务锁而不是“重跑就幂等”来假设。任务本身仍应尽量幂等，但锁是正确性边界。

### 3.4 可观测性

当前 `/api/scheduler` 只反映**当前进程**的 `TaskProgress`，多副本时客户端可能看到
“另一个副本跑完了，但本副本没有记录”。选主方案要补：

- `owner` / `leaseExpiresAt` / `isLeader`；
- 最近 run 的 `runId`、`startedAt`、`finishedAt`、`status`、`error`（共享 DB）；
- leader 变更事件或日志（`[scheduler] leader acquired/lost`）。

只读 API 可以返回集群视角，而不是本进程视角。

## 4. 独立 scheduler 进程（何时值得）

下面这些条件出现时，C 才合理：

- 基础设施任务数量继续增长（例如多市场、多租户、几十个任务）；
- 调度需要独立扩缩容/独立发布，不能跟 Agent 的请求流量耦合；
- 任务需要独立权限/配额/审计（不希望 Serving 进程拥有采集写权限）；
- 需要跨应用复用同一个调度平台；
- 已有 K8s/Job 平台，外部调度比自研更便宜。

形态建议：

```text
jujin-agent-scheduler（同代码仓库的独立 main）
  ├─ 不暴露公网 HTTP
  ├─ 只加载 scheduler + 所需领域服务
  ├─ 单活或自身选主
  ├─ 通过内部 admin API 触发 Agent 任务（如果任务必须留在 Agent）
  └─ 共享 Postgres / 对象存储 / 数据根
```

但当前 7 个固定任务、单一部署形态和 Nginx→BFF→Agent 拓扑，
**拆进程的收益小于新进程的运维成本**。如果未来做，先做“scheduler worker”
而不是把它做成一个公开服务。

## 5. 外部调度器（K8s 场景）

如果生产环境是 Kubernetes，最佳实践通常不是自研 cron：

```yaml
apiVersion: batch/v1
kind: CronJob
metadata:
  name: jujin-collect
spec:
  schedule: "30 15 * * 1-5"
  concurrencyPolicy: Forbid
  startingDeadlineSeconds: 600
  jobTemplate:
    spec:
      template:
        spec:
          containers:
            - name: trigger
              image: curlimages/curl
              args: ["-X", "POST", "http://agent:8082/internal/v1/admin/collect"]
```

要求：

- Agent 提供内部 admin 触发端点（JWT/网络白名单）；
- `concurrencyPolicy: Forbid`，任务自身仍做幂等/锁；
- 用 Job 历史/告警替代 `TaskProgress`；
- 本地/systemd 部署仍用内嵌选主。

这比自研一个 scheduler 服务更符合“平台能力交给平台”的原则。

## 6. 推荐落地顺序

### Phase 1：短期（当前，已完成）

- 保留 `AGENT_SCHEDULER_ENABLED` 手动开关；
- 多副本用例 A=true / B=false；
- 明确这是人工主副本，不是高可用选主。

### Phase 2：推荐（S–M）—— 已完成（2026-11-18）

落地映射：

1. `SchedulerLeasePort`：local `InMemorySchedulerLease` 单进程总是 leader；cloud
   `PostgresSchedulerLease` 用 `cloud_scheduler_lease` 单行 CAS；
2. `SchedulerCoordinator` 自动选主/接管：leader 每 10s 续租（TTL 30s），续租失败暂停
   新触发；standby 每 10s 重试，拿到租约后启动 `ScheduleManager`；
   `AGENT_SCHEDULER_ENABLED=false` 等价 `agent.scheduler.infrastructure-mode=off`，
   `force` 仍必须拿数据库租约；
3. `SchedulerJobPort`：`cloud_scheduler_job_lock` 任务锁 + `cloud_scheduler_run` 账本；
   锁过期接管时旧 `RUNNING` 标 `INTERRUPTED`，长任务独立线程续租；
4. `/api/scheduler` 返回 `mode/leader/owner/leaseExpiresAt/accepting/recentRuns`；
5. 双副本验收由 `SchedulerCoordinatorTest`（选主/接管/续租失败）与
   `PostgresSchedulerPortsTest`（真实 PostgreSQL 租约互斥、任务锁防重、过期接管）覆盖；
   完整双 Agent 冒烟仍需在部署环境跑 `deploy/multi-replica/README.md` 的流程。

### Phase 3：条件性（L）

- 只有当任务数/隔离需求增长，才拆 `jujin-agent-scheduler` 或改用 K8s CronJob；
- 不要为了“看起来微服务”而拆一个共享数据库、共享领域服务的 scheduler。

## 7. 结论

**最佳实践不是“scheduler 必须独立”，而是：**

1. 单机/小规模：进程内 cron 足够；
2. 多副本但任务与业务紧密耦合：**内嵌 + DB 选主 + 任务级锁**（jujin 当前位置）；
3. 平台化/大量任务/独立权限：独立 scheduler 或 K8s CronJob；
4. 不要用服务注册中心（Fleet）解决调度互斥——注册中心解决“发现”，不解决
   “同一任务只能跑一次”。

jujin 应该先走第 2 条。当前手动开关可以作为过渡，但不应作为最终多副本方案。
