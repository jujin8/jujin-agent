# 输入接纳语义审计（P1）

> 状态：已完成（2026-11-16，R15）
> 范围：Agent 的同步/异步聊天、steer、TurnQueue、TurnRunner 会话闸；BFF 的 `/v1/chat` 代理。
> 目标不是重写 coordinator，而是把“这句话到底有没有被接纳”变成可判断的结构化结果。

## 1. 结论

现有实现已经区分了三种正常归宿，但存在两个会**伪造历史**的缺口，以及一个会**误报已启动**的竞态：

1. `TurnFactory.runInteractive` 和队列 drain 在抢会话闸**之前**写 user 消息。闸被拒绝时，事件流里会留下一条“用户说过但根本没跑”的消息；重发一次就出现两遍。
2. 空闲会话收到 steer 时，`submitInteractive` 可能因竞态变成排队或拒绝，但旧代码一律返回 `mode=turn`。客户端会显示“已作为新一轮发送”，实际什么都没启动。
3. steer 的异常路径没有 UNKNOWN。服务端已经可能写入邮箱/队列时抛异常，若回 500，客户端会自然重试并产生重复输入。

R15 修掉这三处，并补上显式 `retryable` 契约；没有引入端到端幂等重放。

## 2. 统一契约

内部 `TurnFactory.Mode`：

```text
STEERED   已进本轮邮箱
QUEUED    已进下一轮队列（带位置）
STARTED   会话空闲，已开始新一轮
REJECTED  明确拒绝（内容问题或容量问题）
UNKNOWN   请求已可能送达，但结果不可确认
```

HTTP wire（`POST /api/sessions/{id}/steer`）：

| 内部 | `mode` | HTTP | `retryable` | 语义 |
|---|---|---|---|---|
| `STEERED` | `steered` | 200 | false | 不要再发 |
| `QUEUED` | `queued` | 200 | false | 已排队，不要再发 |
| `STARTED` | `turn` | 202 | false | 已开始新一轮；保留旧 wire 值兼容客户端 |
| `REJECTED` | — | 400/429 | 视原因 | 400 改内容；429 容量问题可稍后手动重试 |
| `UNKNOWN` | `unknown` | 503 | false | 先查会话事件，禁止自动重发 |

`SteerReceipt.ok()` 只对 `STEERED/QUEUED/STARTED` 为真；`UNKNOWN` 不是成功。
`retryable()` 只对明确的容量拒绝为真，成功/UNKNOWN 一律 false。

## 3. 审计发现与处理

### 已修复

**1. 同步入口先写 user，再抢闸**

`TurnFactory.runInteractive` 原先：

```text
recorder.message("user", message)
  → turns.run(...)  // 忙时直接拒绝
```

现在 user 消息写在 body 内，只有 `TurnRunner` 抢到会话闸、真正开始这一轮之后才落盘。
队列 drain 同样移到 body 内；否则“抢闸失败、放回队首”的条目会留下一条假 user 消息。

**2. 空闲 steer 的竞态被误标成 STARTED**

`steer` 现在检查 `submitInteractive` 的真实受理结果：

- `accepted=false` → `REJECTED`（原因原样带回）
- `reason=queued(n)` → `QUEUED` + position
- 否则 → `STARTED`

**3. 异常边界改成 UNKNOWN**

`SessionHandlers.Steer` 捕获投递异常，回 `503` + `mode=unknown` + `retryable=false`，
不再用普通 500 让客户端按“可重试”处理。

**4. BFF 超时语义**

BFF `/v1/chat` 仍然只有一个 `http.send`，没有重试循环。本次把响应超时明确为：

```text
504 AGENT_TIMEOUT
retryable: false
```

并给所有 BFF 预流错误补上 `retryable:false`。上游收到 500 时也只发一次；新增测试用
stub agent 计数验证，不依赖真实重试逻辑。

### 审计通过、保持不变

- **`queued` 与 `steered` 已结构化区分**：HTTP 用 `mode`，内部用 enum，不靠文案匹配。
- **409 / 429 分离**：会话忙是 409；队列/并发容量不足是 429；内容问题 400。
- **`AWAITING_USER` 不是队列**：审批挂起时用户下一句是新一轮输入（回答/新指令），
  不是“排队到审批之后”。挂起本身由 `TurnState.AWAITING_USER` 表达。
- **队列暂停**：Stop 后新输入只入队，不会静默恢复执行；必须显式 `/continue`。
- **BFF 不做自动重试**：V1 contract 已明确；本次用测试钉住“上游失败只请求一次”。

### 明确不做 / 已知限制

- **没有端到端幂等重放**：ACK 丢失后，客户端不能确认服务端是否受理；契约要求不自动重发，
  只能先查会话事件/消息时间线。`Idempotency-Key` 仍是后续扩展点。
- **没有持久化 steer 去重**：同一内容重发会被当成第二次输入；这是 V1 的取舍，
  不在本步引入去重表。
- **BFF 超时后可能已派发**：504 表示结果不可确认，不表示请求没到 Agent；账单仍由
  `turnId` 对账兜底。

## 4. 测试

```text
TurnFactoryTest.busySyncDoesNotPersistRejectedInput
TurnFactorySteerTest.retryPolicySeparatesAcceptedFromUnknown
TurnFactorySteerTest / TurnFactoryQueueTest（既有三种归宿）
BffChatProxyTest.upstreamFailureIsNotRetried
TurnFactoryQueueTest.stopPausesQueueAndNewInputDoesNotResumeIt
```

验收命令：

```text
mvn -o clean -DskipFrontend=true verify   # Agent 2029 / 0 failed / 3 skipped
mvn -o clean verify                       # BFF 16 / 0 failed
```

## 5. 相关文件

```text
jujin-agent-harness/.../loop/TurnFactory.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/SessionLifecycleHandlers.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/ChatHandlers.java（补 409/429/202 的 retryable）
jujin-bff/.../chat/ChatProxyHandler.java
docs/bff-agent-chat-contract.md
docs/steer-design-2026-11-10.md
```
