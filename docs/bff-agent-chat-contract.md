# BFF → Agent 流式聊天接口契约（V1）

> 状态：契约已确认；Agent 侧 `POST /internal/v1/chat/stream` 已落地文本块生命周期、
> 工具事件与断开取消；BFF `/bff/v1/chat/stream` SSE 代理已接入；Agent 价格表/计价/账单已接入；
> BFF 已按 `turnId` 幂等扣钱包并写账单流水
> 范围：BFF 调用 Agent 的内部聊天接口
> 目标：单请求 SSE，客户端断开即取消；V1 不提供断线恢复
> 契约守卫：`jujin-cloud/cloud-core/src/test/java/com/jujin/agent/cloud/CloudBffContractTest.java`
> 固定 BFF 实际调用的 `/internal/v1/chat/stream` 与账单对账路由，并确认 cloud
> internal API 不夹带 local `/api/**`。

---

## 1. 设计原则

1. **一个请求 = 一轮聊天**
   - 不使用“提交 turn + 轮询/订阅”的两段式；
   - 不把整轮结果聚合成一个 JSON 再返回。

2. **响应就是 SSE**
   - BFF 原样透传或做字段映射，不等待完整回答；
   - 首 token 必须尽快到达客户端。

3. **断开即取消**
   - 客户端关闭连接 → BFF 关闭上游 → Agent 取消本轮；
   - 没有单独的 cancel 接口。

4. **V1 不做恢复**
   - 不提供 `Last-Event-ID`、`after`、事件回放；
   - 流断即中断，客户端展示“已中断”；
   - 用户重发会产生新的一轮。

5. **Agent 是会话事实源**
   - BFF 不保存对话正文；
   - Agent 负责用户消息、最终 assistant 消息、引用和状态。

6. **BFF 是身份与资金边界，Agent 是执行与计费边界**
   - 用户 JWT、账户、钱包、支付在 BFF；
   - Agent 持有 provider key，直接调 provider；
   - Agent 负责用量计量、计价和账单，并随 `turn_end` 上报；
   - BFF 不代理 LLM 数据面，也不重新计算 Agent 的账单；
   - Agent 不信任客户端传入的账户。

### 身份边界

- 用户身份、登录、密码、refresh token、账户归属、支付身份只在 BFF；
- Agent 是资源服务器，只接受 BFF 签发的短时 agent JWT；
- agent JWT 带 `user_id` / `account_id` / `request_id`，Agent 只把它当委托声明；
- Agent 不签发用户 token，不做注册、登录、改密、账户创建/注销；
- Agent 拒绝 body / header 里的 `accountId`、`userId`、`X-JJ-Account`；
- cloud profile 不启用 local account fallback。

---

## 2. 端点与传输

```http
POST /internal/v1/chat/stream
Authorization: Bearer <agent JWT>
Content-Type: application/json
Accept: text/event-stream
X-Agent-Protocol: 1
X-Request-Id: <uuid>
```

### 请求头

| Header | 必填 | 说明 |
|---|---|---|
| `Authorization` | 是 | BFF 签发的短时 agent JWT，`aud=jujin-agent`，含 `account_id` |
| `Content-Type` | 是 | `application/json` |
| `Accept` | 是 | 必须包含 `text/event-stream` |
| `X-Agent-Protocol` | 是 | V1 固定为 `1`；不支持返回 `426` |
| `X-Request-Id` | 否 | BFF 生成；Agent 原样回显并写日志 |

### 成功响应头

```http
HTTP/1.1 200 OK
Content-Type: text/event-stream; charset=utf-8
Cache-Control: no-cache, no-transform
Connection: keep-alive
X-Accel-Buffering: no
X-Agent-Protocol: 1
X-Request-Id: <uuid>
```

要求：

- 每条事件立即 flush；
- 不压缩；
- 不设置 `Content-Length`；
- 不使用 Nginx/BFF 响应缓冲；
- 空闲时发送 SSE 注释心跳：

```text
: ping
```

默认每 15 秒一次。心跳不是业务事件，BFF 可以原样透传，也可以用自己的心跳替代。

---

## 2.1 账单对账端点

BFF 在 SSE 于 `turn_end` 之前断开时，按 `turnId` 从 Agent 拉取已落盘账单：

```http
GET /internal/v1/billing/turns/{sessionId}/{turnId}
Authorization: Bearer <agent JWT>
```

成功（200）：

```json
{
  "turnId": "t_01J...",
  "billing": {
    "amount": "0.00002600",
    "currency": "CNY",
    "priceVersion": "2026-11-15"
  },
  "usage": {
    "inputTokens": 10,
    "outputTokens": 8,
    "cacheCreationTokens": 0,
    "cacheReadTokens": 0
  },
  "usageByModel": [
    {
      "model": "stub-model",
      "inputTokens": 10,
      "outputTokens": 8,
      "cacheCreationTokens": 0,
      "cacheReadTokens": 0
    }
  ]
}
```

未落盘（404）：

```json
{"error":"账单尚未落盘","code":"BILL_NOT_FOUND","turnId":"t_01J..."}
```

Agent 在 Turn 结束时无论 SSE 是否仍连接，都会写 `turn_bill` 会话事件；
BFF 会把 pending 写入 `bff_bill_pending`，后台 `BillingMaintenance` 每 60 秒按 turnId
重拉；超过 `BFF_BILL_RECONCILE_TIMEOUT_MINUTES` 仍拿不到则标记 `TIMEOUT` 并 ERROR 告警。
不伪造金额。

## 3. 请求体

### 最小请求

```json
{
  "sessionId": "s_01J...",
  "message": "分析 600519",
  "options": {
    "hitl": false
  }
}
```

### 字段

| 字段 | 类型 | 必填 | 说明 |
|---|---|---|---|
| `sessionId` | string | 否 | 省略 = 新建会话；提供 = 必须存在且属于当前账户 |
| `message` | string | 是 | 非空，最长 32,000 个 UTF-16 code unit |
| `options` | object | 否 | V1 仅支持 `hitl=false` |
| `options.hitl` | boolean | 否 | 必须为 `false`；V1 不支持审批 |

### 约束

- `accountId`、`userId` 不得出现在 body；账户只从 agent JWT 取。
- `sessionId` 合法字符：`[A-Za-z0-9._-]{1,64}`。
- `sessionId` 不属于当前账户时返回 `404 SESSION_NOT_FOUND`，不泄露是否存在。
- 同一会话同一时间只允许一个活动流；否则 `409 SESSION_BUSY`。
- V1 不排队、不等待、不自动续跑。

### V1 明确不接受的字段

以下字段如果出现且表示启用，返回 `400 UNSUPPORTED_OPTION`，不静默忽略：

```text
attachments
files
options.thinking = true
options.search = true
options.model != "default"
options.hitl = true
```

未知字段按前向兼容忽略；但**已知能力开关**不能假装支持。

---

## 4. SSE 信封

每一帧：

```text
id: <seq>
event: <type>
data: <json>

```

### JSON 信封

```json
{
  "v": 1,
  "seq": 1,
  "type": "turn_start",
  "turnId": "t_01J...",
  "sessionId": "s_01J...",
  "at": 1760000000000
}
```

| 字段 | 说明 |
|---|---|
| `v` | 协议版本，V1 为 `1` |
| `seq` | 从 1 开始单调递增；与 SSE `id` 相同 |
| `type` | 事件类型 |
| `turnId` | 本轮 id；所有事件都带 |
| `sessionId` | 会话 id；`turn_start` / `turn_end` 必带 |
| `at` | epoch millis |

V1 不依赖 `seq` 做恢复；它只用于排序、日志和未来扩展。

---

## 5. 事件定义

### 5.1 `turn_start`

```json
{
  "v": 1,
  "seq": 1,
  "type": "turn_start",
  "turnId": "t_01J...",
  "sessionId": "s_01J...",
  "at": 1760000000000
}
```

语义：

- 请求已通过鉴权、会话校验、忙碌检查；
- Agent 已写入用户消息；
- 后续事件都属于这个 `turnId`；
- 如果是新会话，`sessionId` 在这里返回。

### 5.2 `content_block_start`

```json
{
  "v": 1,
  "seq": 2,
  "type": "content_block_start",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "index": 0,
  "block": { "type": "text" }
}
```

V1 只定义 `text` 块。

- `index` 从 0 开始，单调递增，不复用；
- 工具调用之间如果又产生正文，使用新的 `index`；
- 客户端必须忽略未知 `block.type`，不能因此断流。

### 5.3 `content_block_delta`

```json
{
  "v": 1,
  "seq": 3,
  "type": "content_block_delta",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "index": 0,
  "delta": {
    "type": "text_delta",
    "text": "先看估值"
  }
}
```

V1 只定义 `text_delta`。

- 同一个 `index` 的 `text` 按顺序追加；
- 空字符串可以出现，客户端忽略；
- 不允许在 `content_block_stop` 之后继续向同一个 `index` 发 delta。

### 5.4 `content_block_stop`

```json
{
  "v": 1,
  "seq": 4,
  "type": "content_block_stop",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "index": 0
}
```

### 5.5 `answer_retracted`

```json
{
  "v": 1,
  "seq": 5,
  "type": "answer_retracted",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "index": 0,
  "reason": "missing_evidence"
}
```

- 语义：本轮**先前已经推出去的正文作废**。Agent 在回答引用了本轮没有调用过的工具
  （止损价、策略阈值、单季财务等）时会强制补工具并重写结论，旧正文不能留在界面上。
- 客户端收到后必须清空当前气泡正文（`index` 对应块），再继续接收后续 `content_block_*`。
- 不清空就会出现两段并列结论 —— 这是 V1 契约要求实现，不是可选优化。
- 事件流里不删除旧 delta（审计需要），作废只由这个事件表达。

### 5.6 `tool_started`

```json
{
  "v": 1,
  "seq": 5,
  "type": "tool_started",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "toolCallId": "call_...",
  "name": "web_search",
  "round": 1
}
```

- `round` 是 Agent 内部模型轮次，从 1 开始，便于排序；
- 不暴露工具参数；
- 工具开始前，当前文本块必须先 `content_block_stop`；
- 工具由 Agent 执行，客户端不执行工具。

### 5.7 `tool_finished`

```json
{
  "v": 1,
  "seq": 6,
  "type": "tool_finished",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "toolCallId": "call_...",
  "name": "web_search",
  "status": "ok",
  "ok": true,
  "elapsedMs": 842,
  "succeeded": 3,
  "failed": 0,
  "error": null
}
```

`status` 枚举：

```text
ok
partial
failed
needs_approval
denied
```

V1 不支持审批，所以正常不会出现 `needs_approval` / `denied`；Agent 仍应按真实状态映射，不能把未执行说成失败。

工具失败不是整轮失败：

- `tool_finished.status=failed` 后，模型可以继续；
- 只有整轮无法继续时才发 `error`。

### 5.8 `citation`

```json
{
  "v": 1,
  "seq": 7,
  "type": "citation",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "id": "E1",
  "url": "https://example.com/report",
  "title": "示例报告",
  "siteName": "example.com",
  "publishedAt": "2026-11-14",
  "summary": "摘要，最多 300 字",
  "startIndex": 12,
  "endIndex": 18
}
```

规则：

- V1 在正文结束后、`turn_end` 之前发送；
- 一条引用一个事件；
- `id` 是会话级 `E#`；
- `startIndex` / `endIndex` 是最终正文中的 UTF-16 code unit 偏移；
- 未知位置用 `-1`；
- 没有引用就不发；
- V1 不做 `citations_delta` 的逐字增量。

### 5.9 `turn_end`

```json
{
  "v": 1,
  "seq": 8,
  "type": "turn_end",
  "turnId": "t_01J...",
  "sessionId": "s_01J...",
  "at": 1760000000000,
  "stopReason": "end_turn",
  "incomplete": false,
  "usage": {
    "inputTokens": 7225,
    "outputTokens": 210,
    "cacheCreationTokens": 0,
    "cacheReadTokens": 0
  },
  "billing": {
    "amount": "0.42",
    "currency": "CNY",
    "priceVersion": "2026-11-14"
  }
}
```

`stopReason`：

| 值 | 含义 | `incomplete` |
|---|---|---|
| `end_turn` | 正常完成 | false |
| `max_tokens` | 达到输出上限 | true |
| `refusal` | 模型明确拒绝 | false |
| `max_turns` | 达到轮数上限 | true |
| `context_overflow` | 上下文放不下 | true |
| `aborted` | 服务端主动中止 | true |

`usage`：

- 是本轮所有 LLM 调用的**聚合用量**，不是最后一次调用；
- 未知时整个字段为 `null`；
- 已知时四个字段都是非负整数；
- BFF 直接按 `turn_end.billing` 入账，不需要 Agent 再回调 BFF；
- 如果一轮里出现多模型/fallback，可选 `usageByModel`：

```json
"usageByModel": [
  {
    "model": "provider-model-name",
    "inputTokens": 7000,
    "outputTokens": 180,
    "cacheCreationTokens": 0,
    "cacheReadTokens": 0
  }
]
```

- Agent 同时保留 usage ledger，供审计/对账。

`billing`：

- Agent 计价后的本轮账单；
- `amount` 是十进制字符串，不用浮点数；
- `currency` 目前固定 `CNY`；
- `priceVersion` 是 Agent 使用的价格表版本；
- 没有可计费用量时为 `null`；
- BFF 只做钱包入账，不重新计价。

`turn_end` 是正常终止帧；之后 Agent 关闭 SSE。

### 5.10 `error`

```json
{
  "v": 1,
  "seq": 9,
  "type": "error",
  "turnId": "t_01J...",
  "at": 1760000000000,
  "code": "MODEL_ERROR",
  "message": "模型调用失败",
  "retryable": false,
  "requestId": "req_..."
}
```

语义：

- 发生在 HTTP 200 之后；
- 可以在已经输出部分正文之后发生；
- 发送后关闭流；
- 不再发送 `turn_end`；
- BFF 必须保留已收到的部分内容，并把它标记为未完成/失败，不能补成完整回答。

错误码：

```text
MODEL_ERROR
MODEL_TIMEOUT
PROVIDER_ERROR
PERSISTENCE_FAILED
INTERNAL
```

`retryable` 只是提示，不授权 BFF 自动重试。

### 5.11 心跳

```text
: ping
```

- 默认 15 秒；
- 不是 `message` 事件；
- 客户端/BFF 忽略；
- BFF 可以自己产生心跳，不必依赖 Agent 的心跳。

---

## 6. 事件顺序

正常文本：

```text
turn_start
content_block_start(index=0, text)
content_block_delta(index=0, "先看")
content_block_delta(index=0, "估值")
content_block_stop(index=0)
citation(E1)
turn_end(end_turn)
```

带工具：

```text
turn_start
content_block_start(index=0, text)
content_block_delta(index=0, "...")
content_block_stop(index=0)
tool_started(web_search)
tool_finished(web_search, ok)
content_block_start(index=1, text)
content_block_delta(index=1, "...")
content_block_stop(index=1)
citation(E1)
turn_end(end_turn)
```

模型直接调工具、没有正文：

```text
turn_start
tool_started(...)
tool_finished(...)
content_block_start(index=0, text)
...
turn_end(end_turn)
```

失败：

```text
turn_start
content_block_start(index=0, text)
content_block_delta(index=0, "...")
error(MODEL_ERROR)
```

客户端断开：

```text
turn_start
content_block_start(index=0, text)
content_block_delta(index=0, "...")
# 连接关闭；不保证 turn_end/error
```

---

## 7. HTTP 错误（流开始前）

流开始前的错误使用普通 JSON，不能先返回 200 再发错误事件。

```json
{
  "error": "会话正在执行另一轮",
  "code": "SESSION_BUSY",
  "retryable": false,
  "requestId": "req_..."
}
```

`retryable` 一律只是提示；BFF 对已经派发的聊天请求**不自动重试**。

| HTTP | code | 场景 |
|---|---|---|
| 400 | `INVALID_REQUEST` | JSON 非法、缺 message |
| 400 | `MESSAGE_TOO_LONG` | 超过 32,000 |
| 400 | `UNSUPPORTED_OPTION` | hitl/thinking/search/model/attachments |
| 400 | `ACCOUNT_IN_BODY` | body 里出现 accountId/userId |
| 401 | `UNAUTHORIZED` | 缺 token / token 无效 |
| 403 | `ACCOUNT_FORBIDDEN` | 账户不存在/无权 |
| 404 | `SESSION_NOT_FOUND` | sessionId 不存在或不属于当前账户 |
| 406 | `NOT_ACCEPTABLE` | Accept 不含 text/event-stream |
| 409 | `SESSION_BUSY` | 同会话已有活动流 |
| 413 | `PAYLOAD_TOO_LARGE` | 请求体超限 |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | 非 application/json |
| 426 | `PROTOCOL_VERSION_UNSUPPORTED` | X-Agent-Protocol 不支持 |
| 429 | `AGENT_BUSY` | 全局容量不足 |
| 503 | `MODEL_UNAVAILABLE` | 未配置模型/模型不可用 |
| 504 | `AGENT_TIMEOUT` | Agent 响应超时；结果不可确认，不自动重发 |
| 500 | `INTERNAL` | 未分类内部错误 |

`409 SESSION_BUSY` 是 V1 的明确选择：

```text
不排队、不等待、不自动续跑
```

BFF 应提示用户“当前会话正在回答”，而不是自动重试。

---

## 8. 取消与断开

### 触发

```text
App 关闭连接
  → BFF 写失败/读取到 EOF
  → BFF 关闭 Agent 请求
  → Agent 检测到 SseEmitter 关闭
  → 设置本轮取消标记
  → AgentLoop 在下一个安全点停止
  → 关闭在飞的 LLM HTTP 请求
```

### 保证

- Agent 必须在一个心跳周期（≤15 秒）内感知断开；
- 工具取消是协作式的，阻塞中的工具可能晚于安全点结束；
- 客户端断开后，Agent 不再发送 `turn_end`；
- 已经写入的用户消息保留；
- 不把半截 assistant 文本写成可用历史；
- 记录 `assistant_status`（`ABORTED`）；
- BFF 不得自动重试已发出的聊天请求。

### 不保证

- 已发出的 provider 请求一定立即停止；
- 已经产生的 provider 费用一定回滚；
- 非协作工具一定立即停止；
- 断开后能恢复。

V1 接受这些限制。

---

## 9. 持久化

Agent 负责：

1. 开始轮次前写 user message；
2. 正常结束后写 assistant message（正文、citations、stop、kind、usable）；
3. 失败/取消后写 `assistant_status`，不写半截 assistant 为可用消息；
4. 保存 usage（如果可用）；
5. 保存 `turnId` 到日志/事件（可选）。

BFF 不负责：

- 保存对话正文；
- 生成第二套历史；
- 在 Agent 之外重写 citations；
- 用客户端传来的 usage 计费。

---

## 10. 计费

- Agent 负责**用量计量、计价、账单**：每次 LLM 调用记录 input/output/cache tokens，按自己的价格表计算本轮账单；
- Agent 保留 usage ledger 与 bill ledger，用于审计/对账；
- BFF 负责**资金**：钱包、支付、退款、信用额度、欠款；
- 正常路径：BFF 只从 `turn_end.billing` 读取本轮账单并入账；没有 Agent→BFF 的逐次计费回调；
- 断开/缺少 `turn_end`：BFF 按 turnId 从 Agent 拉取 `turn_bill` 补扣；仍未落盘则记录待对账，不伪造账单；
- Agent 不直接改 BFF 钱包/欠款；BFF 不重新计价、不根据客户端传的 usage 计费；
- 如果未来要让 BFF 负责计价，价格表必须整体迁回 BFF，不能两边各算一套。

---

## 11. BFF 的责任

1. 校验 App 用户 JWT；
2. 解析账户，不能信任 body 里的账户；
3. 签发 agent JWT；
4. 生成 `X-Request-Id`；
5. 打开 Agent SSE，逐帧转发；
6. 不缓冲、不聚合、不改写正文；
7. 将内部事件映射为公开 `/bff/v1/chat/stream` 事件；
8. 读取 `turn_end.billing`，按账单金额入账；SSE 提前断开时按 `turnId` 调
   `GET /internal/v1/billing/turns/{sessionId}/{turnId}` 补拉账单；缺少时不做入账，
   记录 `usage_unknown`，如有预授权则释放；
9. App 断开时关闭上游；
10. 上游 EOF 但没有 `turn_end`/`error` 时，向 App 发中断错误，保留已收到内容；
11. 不自动重试已发出的聊天请求；
12. 不调用 provider，不代理 LLM 数据面；
13. 不把 Agent 的 `/rpc/**` 或 `/internal/**` 暴露给 App；
14. 记录首 token 延迟、总时长、事件数、取消、错误。

建议超时：

```text
连接 Agent：5s
Agent 空闲读：45s（心跳 15s）
单轮总上限：30min（可配置）
Nginx 读超时：3600s
```

外层必须大于内层。

---

## 12. Agent 的责任

1. 校验 agent JWT、账户、会话归属；
2. 同会话只允许一个活动流；
3. 写 user message；
4. 直接调用 provider；provider key 只在本进程；
5. 用 `TurnExecution` 的 streaming 模式产生 `model_delta`；
6. 把模型正文增量包装成 `content_block_*`；
7. 工具开始/结束发 `tool_*`；
8. 正文结束后发 `citation`；
9. 发 `turn_end` 或 `error`；
10. 每条事件 flush；
11. 空闲发心跳；
12. 断开时取消本轮并关闭在飞 LLM 请求；
13. 正常结束后持久化 assistant 消息；
14. 记录 usage ledger 与 bill ledger，把本轮聚合用量和账单放进 `turn_end`；
15. Turn 结束时无论 SSE 是否连接，都写 `turn_bill` 会话事件，供 BFF 按 turnId 对账；
16. 不向 App 暴露 provider key/model、工具参数/结果；
17. 不把失败伪造成成功回答。

---

## 13. 版本与兼容

- `X-Agent-Protocol: 1`；
- 事件 `v: 1`；
- 加字段不升版本；
- 加新事件类型不升版本，旧客户端必须忽略未知 `type`；
- 加新 `block.type` / `delta.type` 不升版本，旧客户端必须忽略；
- 删除/重命名字段、改变语义必须升版本；
- V1 不实现压缩/二进制协议。

---

## 14. V1 明确不做

### 14.1 恢复与重连

```text
不做 Last-Event-ID
不做 after 参数
不做事件回放
不做断线续传
不做跨副本 live stream
不做多端同步
```

### 14.2 任务控制

```text
不做 POST /interrupt
不做 steer
不做审批 / HITL
不做队列
不做自动续跑
不做后台 turn
不做任务查询/轮询
```

### 14.3 内容能力

```text
不做附件/文件上传
不做图片/PDF
不做 thinking 流
不做模型选择
不做搜索开关
不做客户端工具调用
不做标题生成
不做逐字 citations_delta
不做工具参数/结果展示
```

### 14.4 可靠性

```text
不做幂等重放
不做自动重试
不做断线恢复
不做半截 assistant 入库
不做 provider 费用回滚保证
不做非协作工具的强制终止
```

### 14.5 协议

```text
不暴露 Anthropic / OpenAI 原始协议
不暴露 provider key
不暴露 provider model 名
不暴露内部 tool registry
不通过 /rpc/** 承载聊天流
```

---

## 15. 后续扩展点

V1 已经预留但不实现：

| 扩展 | 预留 |
|---|---|
| 断线恢复 | `seq` / `turnId` / SSE `id` |
| 事件回放 | `turnId` + 服务端事件存储 |
| 附件 | 请求体预留 `attachments`，V1 拒绝 |
| thinking | 新 `block.type=thinking` |
| 审批 | `tool_finished.status=needs_approval` + 审批端点 |
| steer | 独立 `POST /internal/v1/sessions/{id}/steer` |
| 多模型 | `options.model` |
| 幂等 | `Idempotency-Key` |
| 增量引用 | `citations_delta` |

---

## 16. 验收标准

1. `curl -N` 能按顺序看到 `turn_start`、文本增量、`turn_end`；
2. 首 token 不被 BFF/Nginx 缓冲；
3. 工具调用前文本块正确 `content_block_stop`；
4. 工具结束后新文本块使用新 `index`；
5. 引用位置与最终正文一致；
6. `usage` / `stopReason` 正确；
7. 同会话并发请求返回 409；
8. 断网/关闭 curl 后 Agent 取消本轮，不再继续生成；
9. 断开后不产生可用的半截 assistant 历史；
10. 流中错误保留已输出正文并明确标记失败；
11. 超过 60 秒的静默期有心跳，不被代理切断；
12. 不出现 provider key、provider model、工具参数泄露。

---

## 17. 实现注意（基于当前代码）

1. 现有同步 `POST /internal/v1/chat` 保持不动；流式入口是独立的 `chat/stream` handler。
2. 流式入口通过 `TurnFactory.runInteractiveStreaming` 执行：持久化语义仍与同步路径同一套，`TurnRunner` 把已写盘的 envelope 旁路给 SSE，不订阅 `SessionHub`。
3. `SseEmitter.pipe` 的订阅取消已经承担断开检测：客户端断开 → 队列 cancel → `TurnRunner.cancel`；不需要框架新增 `onClose` 回调。
4. LLM 调用直接走 Agent 的 `LlmClientDefault`，使用 Agent 自己的 `LLM_API_KEY`；`CloudGatewayTokenClient`/BFF Gateway 端点已删除。计费由 Agent 计价、BFF 从 `turn_end.billing` 入账，不新增 Agent→BFF 计费回边。
5. 不要把聊天流走 `GET /api/sessions/{id}/events`；V1 的契约是单请求流，不依赖 `SessionHub`。
6. BFF 代理已使用 `HttpClient` + `BodyHandlers.ofInputStream()` + `SseEmitter` 逐帧转发，不能用 `BodyHandlers.ofString()`。
7. Nginx 必须关闭 `proxy_buffering`、`proxy_cache`、`gzip`，并放大 `proxy_read_timeout`。
8. `turn_end` 之后 Agent 必须关闭流；BFF 不能继续等待。

---

## 18. 代理白名单与运维端点

BFF 对 Agent 的转发是 **deny-by-default**：`BffProxyRoutes.ALLOWED` 是唯一可达面，
不在表里的 `/bff/v1/**` 一律 `404 {"error":"not_found"}`，既不会打到 Agent，也不返回 403
（避免暴露"端点存在但无权"、被用来枚举）。

- `ALLOWED`：`CloudClientHttpModule` + `CloudInternalHttpModule` 的客户端面路由
  （聊天/会话/行情/自选/报告/调度 CRUD 等），当前 97 条；
- `DENIED`：运维/全局端点，当前 9 条：
  `GET /internal/v1/scheduler`、`GET /internal/v1/scheduler/status`、
  `POST /internal/v1/scheduler/{id}/run`、`GET /internal/v1/scheduler/{id}/status`、
  `GET /internal/v1/metrics`、`GET /internal/v1/metrics/llm`、
  `GET /internal/v1/metrics/debate`、`GET /internal/v1/metrics/storage`、
  `GET /internal/v1/health/all`；这些只在私网由运维直连 Agent；
- 模板段 `{id}` 匹配任意非空路径段；方法不匹配同样 404；
- `scripts/check-contracts.py` 校验 ALLOWED∪DENIED 都存在于 cloud-internal 契约、
  两表无交集，并输出 `bff-proxy=allow N / deny M`；
- 新增 Agent 路由不会自动暴露：要加进 `BffProxyRoutes.ALLOWED` 才会经 BFF 可达。
