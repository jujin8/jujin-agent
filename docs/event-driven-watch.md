# 事件驱动盯盘（P1-1）

> 2026-11-16。目标：把"到点跑一次定时播报"升级为"内部事件触发一次轻量只读复核"。
> 本轮**不做公网 webhook 入口**，也不让事件正文进 system prompt。

## 1. 数据流

```text
价格预警 / 巨潮公告 / 东财资金流
        │  WatchScanner（定时 10 分钟 + collect 后补扫价格）
        ▼
WatchEvent（不可信线索，eventId 幂等）
        │  WatchService
        │   ├─ 按 eventId 去重（事件流持久化）
        │   ├─ 15 秒合并
        │   ├─ 同账户单飞
        │   ├─ 两轮至少间隔 5 分钟
        │   └─ 每日最多 20 次复核
        ▼
WatchReviewAgent（只读策略：读/联网放行，写/ask_user/deep_diagnosis 拒绝）
        │  prompt 里的 <untrusted_watch_events> JSON 只在 user 消息
        ▼
会话 `watch`：user 事件块 + assistant 复核结论
        │
        └─ NotifyEvent.WatchReview → SSE `watch:review`
```

## 2. 事件模型

`WatchEvent` 的字段：

```text
eventId, kind, accountId, code, name, market, source, observedAt, summary, facts
```

`kind`：

| 类型 | 来源 | 触发条件 |
|---|---|---|
| `PRICE` | 用户价格预警 `/api/alerts` | 现价越过目标价（原有预警语义） |
| `ANNOUNCEMENT` | 巨潮公告 | 近 1 日新公告，标题不含财报关键词 |
| `EARNINGS` | 巨潮公告 | 标题/类型含年度报告、季报、业绩预告/快报、财务报告 |
| `FUND_FLOW` | 东财资金流 | 主力净流入绝对值 ≥ 1 亿，工作日交易时段 |

`eventId` 是**幂等键**：

- 价格：`price:<account>:<code>:<direction>:<target>`；
- 公告：`announcement:<account>:<code>:<date>:<title hash>`；
- 资金流：`fundflow:<account>:<code>:<date>:<direction>`（同一天同方向只一次）。

事件正文来自外部数据，**一律视为不可信**：只作为待核实线索，不是用户指令。
扫描器不做 LLM 判断；结论只由后续只读复核给出。

## 3. 合并、去重、限流

`WatchService` 的状态落在账户的 `watch` 会话事件流（`watch_event` / `watch_review`），
不新增数据库表：

- **去重**：`eventId` 扫描事件流恢复，重复扫描不重复入库；
- **pending 恢复**：重启后从 `watch_event` + `watch_review.eventIds` 重建未复核事件
  （保持事件流顺序）；`WatchScanner.scan()` 开头调用 `resumePending()`，给非空且未在
  复核的账户安排合并窗口后的 flush。已复核、因每日上限跳过（同样写了 review）的事件
  不会重新入队；复核进行中崩溃、尚未写 review 的事件会被恢复（at-least-once）；
- **合并窗口**：默认 15 秒，一次扫描的多条事件合成一个复核批次（每批最多 8 条）；
- **单飞**：同一账户同时最多一轮复核；新事件进 pending；
- **最小间隔**：默认 5 分钟（按复核开始时间）；
- **每日上限**：默认 20 次；达到上限时写一条 `watch_review ok=false` 的跳过记录，
  不静默吞事件。

配置（可由 config/env/sysprop 覆盖）：

```text
agent.scheduler.watch = 0,10,20,30,40,50 9,10,11,13,14,15 * * 1-5
agent.watch.merge-window-ms = 15000
agent.watch.min-interval-ms = 300000
agent.watch.max-reviews-per-day = 20
agent.watch.fund-flow.min-yi = 1.0
agent.watch.announcement.lookback-days = 1
```

## 4. 只读复核

`WatchReviewAgent` 不经过交互式 `TurnFactory`（没有人回答审批/问题），而是：

- 使用 `TurnRunner` 的 `PROGRAM` 轮次；
- 策略 `ApprovalPolicy.unattended(Set.of())`：
  - `READ` / `NETWORK` 放行（行情、公告、web_fetch 是复核手段）；
  - `WRITE` 拒绝（改自选/画像/定时任务、保存报告等）；
  - 额外硬拒绝 `ask_user`（会登记待答问题）与 `deep_diagnosis`（会发起分钟级 full 深挖）；
- 事件 JSON 放在 user 消息里的 `<untrusted_watch_events>` 边界内，
  system prompt 保持稳定；提示明确要求先核实再下结论，证据不足说“无法确认”。

失败（模型错误/超时/复核无正文）会写 `watch_review ok=false`，不会把失败当成功。

## 5. API 与可观测性

```http
GET /api/watch
```

返回：

```json
{
  "sessionId": "watch",
  "pending": 0,
  "running": false,
  "reviewsToday": 1,
  "maxReviewsPerDay": 20,
  "lastReviewAt": "2026-11-16T08:09:36.485Z",
  "events": [ ...最近 20 条 watch_event... ],
  "reviews": [ ...最近 5 条 watch_review... ]
}
```

完整复核正文在 `GET /api/chat/history` 的 `watch` 会话里；SSE 会收到
`watch:review`（带 summary/turnId/ok，不推外部 Webhook）。

## 6. 验证

- `WatchEventTest`：四类事件、幂等键、财报分类、untrusted prompt 边界；
- `WatchServiceTest`：去重、15 秒合并、最小间隔 pending、复核异常不抛；重启后从事件流
  恢复 pending 并复核、已复核/上限跳过不恢复、损坏 `watch_event` 跳过不崩；
- `WatchEventTest`：`toMap`/`fromMap` 往返、未知 kind/损坏时间/缺字段被拒绝；
- `WatchReviewAgentTest`：写工具被 DENY，prompt/assistant 落到 `watch` 会话；
- `WatchScannerTest`：交易时段（周末/午休/收盘后）；
- `AlertServiceAccountTest`：多条预警同时命中不触发 CME，并带触发价；
- `ApprovalDenyToolTest`：名字级 DENY 优先于 READ 放行。

全量：Agent **2079 passed / 0 failed / 3 skipped**；路由 **145 → 146**（新增 `/api/watch`）。

真机（本轮 pending 恢复之前）：重启后 `GET /api/watch` 返回空快照；创建价格预警并手动触发 `watch` 调度，
事件入库 → 15 秒合并 → 只读复核完成（一次 LLM 轮，行情工具确认价格），
`/api/watch` 与 `watch` 会话均可见；测试预警/会话已清理。

## 7. 已知边界 / 非目标

- **不做公网 webhook 入口**；`WatchReview` 只走 SSE，不推外部 webhook；
- pending 队列在内存里加速，但启动时从 `watch_event` + `watch_review.eventIds` 恢复
  未复核事件，不新增数据库表；已复核事件不会被重复复核；
- 失败复核不自动重试（`watch_review ok=false` 也是“已处理”，不会重新入 pending）；
- 已因每日上限跳过的事件同样已写 review，不会在重启后重新排队；
- 不做交易日历/节假日判断，只排除周末与午休/收盘后；
- 公告/资金流只覆盖 A 股；美股/港股目前只有价格预警事件；
- 外部源失败只跳过本次（日志 debug），不生成“没有事件”的假成功；
- 复核失败不自动重试（避免失败事件每分钟重烧模型）；达到上限会显式记录跳过；
- 复核结论写进 `watch` 会话，目前没有独立的“事件中心”前端页面；`GET /api/watch`
  提供最近事件/复核状态供后续 UI 使用。
