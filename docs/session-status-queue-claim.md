# 会话状态快照与队列 claim（P1-3）

> 2026-11-16。两个目标：
> 1. `GET /api/sessions/{id}/status` 现算一份只读状态快照；
> 2. 队列出队使用 `claim(generation) + settle(ok)` 凭证，流启动失败时原条目回队首，
>    不再依赖调用方自觉 `offerFront`。

## 1. 状态快照

```http
GET /api/sessions/{id}/status
```

返回：

```json
{
  "sessionId": "s1",
  "lastSeq": 12,
  "turnState": "IDLE",
  "live": false,
  "running": false,
  "awaitingApproval": false,
  "approvalId": "",
  "awaitingQuestion": false,
  "questionCount": 0,
  "queued": 0,
  "inflight": 0,
  "steerPending": 0,
  "queuePaused": false,
  "queueFull": false,
  "occupied": false,
  "canAccept": true,
  "admission": "immediate"
}
```

语义：

- `lastSeq`：当前会话事件流的最后一个 seq；客户端 `/continue` 后从它之后续订阅；
- `running`：TurnRunner 租约在跑，或 turnState 为 `RUNNING`（含异步轮）；
- `awaitingApproval`：`PendingApprovals.pending`，此时新输入拒绝（见 TurnFactory）；
- `awaitingQuestion`：独立 `ask_user` 待答问题；**不阻塞新输入**；
- `queued`：尚未 claim 的队列条数；`inflight`：已 claim 未 settle；
- `steerPending`：当前轮插话邮箱条数；
- `canAccept`：未待审批且队列未满（运行中仍可排队）；
- `admission`：`immediate` / `queued` / `blocked`；
- `occupied`：running 或待审批（不应开新一轮的状态）。

本接口**不缓存、不写状态**：每次从 SessionStore / TurnRunner / TurnQueue / PendingApprovals /
PendingQuestions 现算。会话不存在返回 404 `SESSION_NOT_FOUND`。

## 2. 队列 claim

`TurnQueue.claim(key)` 原子出队并生成代数凭证：

```text
claim = { item, generation, key }
```

调用方必须 `settle(claim, ok)`：

- `ok=true`：这一条已被本轮消费（业务失败也算消费，避免自动重复副作用）；
- `ok=false`：流/闸没有真正启动，把原条目放回**队首**；
- 旧 claim 被新 claim 取代后，旧 settle 返回 false，不得再改队首。

`TurnFactory.drainSameThread` 已改用 claim/settle，并在 `finally` 中兜底：

- `turns.run` 抢闸失败 → settle(false)，条目回到队首；
- body 抛异常/进程内异常 → 未消费，settle(false)；
- 正常进入 body（即使业务失败）→ settle(true)，不自动重跑。

## 3. 为什么不是第二份持久状态

- `queued` / `inflight` 是队列当前事实；`awaitingApproval` 是事件流折叠；`running` 是
  租约；`turnState` 是事件流。状态接口只做投影，不另存一份会漂移的快照。
- pending 的审批/问题都在事件流里，重启后仍可折叠。

## 4. 测试

- `SessionStatusServiceTest`：空闲、排队、待审批、待答问题、运行中五种快照；
- `TurnQueueClaimTest`：失败回队首、成功消费、旧凭证不能改队首、clear 使凭证失效；
- 既有 TurnQueue / QueueRecovery / TurnFactory 测试全部保留。

全量：Agent **2095 passed / 0 failed / 3 skipped**；路由 **146 → 147**（新增 status）。

## 5. 已知边界

- claim 凭证是进程内/队列后端内的临时状态，不持久化；进程在 claim 后崩溃仍可能丢一条
  （与原来的 poll 相同，重启恢复只能看到 queue.json 中尚未出队的条目）；
- 状态快照只读，不替客户端做“发送/排队/拒绝”的决定；客户端仍以 HTTP 语义为准；
- `canAccept=true` 表示“输入能被受理（可能排队）”，不表示同步 `/api/chat` 一定 200；
  运行中同步入口仍返回 409，异步/steer 可排队。
