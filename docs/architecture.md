# jujin-agent 目标架构

> 状态：目标架构，2026-11-15 确认；2026-12-11 按新 BFF/支付退款更新
> 范围：App、Nginx、BFF、Agent、Provider 的边界与数据流
> 当前代码：Gateway 已删除，BFF 是独立服务；provider key/LLM 调用在 Agent。
>
> **版本称呼**：`cloud 版` = BFF + Agent（cloud profile）+ PostgreSQL；
> `local 版` = Agent（local profile）+ SQLite。本文的 BFF/Agent/Provider 拓扑
> 描述的是 cloud 版；local 版不经过 BFF/PostgreSQL。
>
> **V1 与当前 Agent 能力的关系**：下文“不排队、不 steer、不审批”等是
> BFF-facing V1 最小契约，不是 Agent 的能力边界。Agent 已实现 HITL、steer、
> 队列、rewind、问题卡片；BFF/前端是否接入以各自契约为准。

---

## 1. 结论

```text
App
 │ HTTPS
 ▼
Nginx
 │
 ▼
BFF
 │  agent JWT
 ▼
Agent ──────────────► Provider
 │
 │  turn_end.billing（SSE 响应的一部分）
 ▼
BFF 钱包/支付入账
```

固定边界：

| 层 | 负责 |
|---|---|
| Nginx | TLS、入口 LB、静态资源、SSE 透传 |
| BFF | 用户身份、账户、钱包、支付、App API、Agent SSE 代理 |
| Agent | 会话、工具、量化执行、LLM 调用、provider key、usage、计价、账单 |
| Provider | 只接受 Agent 的请求 |

一句话：

```text
BFF：身份 + 钱
Agent：执行 + 用量 + 计费
```

---

## 2. 去掉的东西

不再保留：

```text
独立 Token Gateway 服务
BFF 里的 provider key
BFF 的旧 /v1/chat/completions（已由 POST /bff/v1/chat/stream 取代）
BFF 的模型价格表
Agent → BFF 的 gateway token
Agent → BFF 的整条 LLM SSE
Agent → BFF 的逐次计费回调
```

`jujin-gateway` 服务、仓库、BFF Gateway 端点和 Agent gateway-token 通道均已删除；
provider key、LLM 调用、计价和账单全部在 Agent。

---

## 3. 身份边界

用户身份只在 BFF：

```text
注册、登录、密码、refresh token
账户归属、支付身份
钱包、信用额度、欠款
```

Agent 是资源服务器：

- 只接受 BFF 签发的短时 agent JWT；
- JWT 带 `user_id`、`account_id`、`request_id`；
- Agent 只把它当**委托声明**，不做用户登录；
- Agent 不签发用户 token；
- Agent 拒绝 body/header 里的 `accountId`、`userId`、`X-JJ-Account`；
- cloud profile 不启用 local account fallback。

Agent 仍然有自己的服务身份：

```text
验证 agent JWT
数据库凭证
服务注册/健康检查
内部调用身份
```

这不是第二套用户身份。

---

## 4. LLM 与 Provider

Agent 直接调用 provider：

```text
LLM_BASE_URL   → provider
LLM_API_KEY    → provider key
```

Agent 负责：

- provider 重试/fallback；
- 流式解析；
- usage 提取；
- 模型配置；
- 错误分类；
- 把正文增量、工具事件、引用、usage、账单写进 SSE 响应。

BFF 不持有 provider key，也不代理 LLM 数据面。

---

## 5. 计费

Agent 负责**计量、计价、账单**：

```text
每次 LLM 调用：
  input/output/cache tokens
  → 按 Agent 价格表计算
  → 汇总成本轮账单
```

BFF 负责**资金**：

```text
钱包
充值 / 支付 / 退款
信用额度 / 欠款
账单入账
```

充值/退款走新 BFF：

```text
POST /bff/v1/wallet/topups
POST /bff/v1/wallet/topups/{topupId}/refund
POST /bff/v1/payments/callback                 # generic HMAC
POST /bff/v1/payments/callback/{provider}      # wechat/alipay
POST /bff/v1/payments/refund/callback/{provider}
```

退款状态机为 `PAID -> REFUNDING -> REFUNDED`；微信退款回调按
`provider + event_id` 幂等去重并校验时间戳；回调丢失时后台主动回查
`RefundService.queryByOutRefundNo`。

正常路径：

```text
BFF 发起聊天
  → Agent 执行并产生 turn_end.billing
  → BFF 从 SSE 读取 billing
  → 钱包入账
```

没有：

```text
Agent → BFF /billing/reserve
Agent → BFF /billing/settle
Agent → BFF /billing/release
```

`turn_end.billing`：

```json
{
  "amount": "0.42",
  "currency": "CNY",
  "priceVersion": "2026-11-14"
}
```

`usage` 单独放在 `turn_end.usage`，是本轮所有 LLM 调用的聚合。

缺少 `turn_end`（断线/崩溃）时 BFF：

```text
Agent 在 Turn 结束时独立写 turn_bill（不依赖 SSE 是否连接）
BFF 按 turnId 调 GET /internal/v1/billing/turns/{sessionId}/{turnId}
拿到账单 -> 幂等扣钱包并关闭 pending
404/尚未落盘 -> BFF pending 表 + 后台定时对账
超过 BFF_BILL_RECONCILE_TIMEOUT_MINUTES -> TIMEOUT + ERROR 告警
```

这是 BFF → Agent 的对账拉取，不是 Agent → BFF 的计费回边。

---

## 6. 聊天数据流

BFF-facing 单请求 SSE：

```text
App POST /bff/v1/chat/stream
  → Nginx
  → BFF 校验用户 JWT，签 agent JWT
  → Agent POST /internal/v1/chat/stream
  → Agent 调 provider / 工具
  → SSE 逐帧返回
  → BFF 逐帧转发
  → App
```

Agent 侧能力已扩展（HITL、steer、队列、rewind），BFF 是否暴露以
`external-app.openapi.json` 和 BFF 路由为准。

关键约束：

- 一个请求 = 一轮聊天；
- 客户端断开 → BFF 关闭上游 → Agent 取消；
- 不提供断线恢复；
- 不排队、不 steer、不审批（V1）；
- 同会话同一时间只允许一个活动流。

接口契约见：

```text
docs/bff-agent-chat-contract.md
```

事件生命周期：

```text
turn_start
content_block_start
content_block_delta
content_block_stop
tool_started
tool_finished
citation
turn_end
```

错误：

```text
流开始前：非 2xx JSON
流开始后：SSE error，保留已输出正文
```

---

## 7. 当前实现状态

截至 2026-12-11：

| 项 | 状态 |
|---|---|
| 目标架构 | 本文确认 |
| BFF → Agent 契约 | `docs/bff-agent-chat-contract.md` |
| `POST /internal/v1/chat/stream` | 已实现文本块、工具事件、断开取消 |
| Agent 账单值对象 | `AgentBill` + `TurnExecution.Result.billing` |
| 真实 SSE 执行 | Agent 侧已实现 |
| 真实计价/账单账本 | Agent 计价/账单 + BFF 钱包幂等入账已实现 |
| 断线补扣 | Agent `turn_bill` 落盘；BFF 按 turnId 拉取对账 |
| BFF 代理 | 已实现 `/bff/v1/chat/stream`，SSE 逐帧透传 |
| BFF 支付/退款 | 微信 API v3、支付宝当面付；充值退款状态机与回查 |
| BFF 账单超时告警 | TIMEOUT + Webhook 告警与退避 |
| Nginx SSE | `deploy/nginx/jujin.conf`；本机 `nginx -t` + HTTP/2 SSE E2E 已通过 |
| BFF→Agent 真实进程 E2E | 新 BFF + cloud Agent + PostgreSQL + Qwen4 已跑通登录/SSE/充值退款 |
| Gateway 清理 | 已完成：服务/仓库/BFF 端点/Agent token 通道已删除 |

---

## 8. 基础设施影响

### 8.1 数据库

```text
BFF：身份、账户、钱包、支付、billing 入账
Agent：会话、工具、usage、价格、账单
```

BFF 与 Agent 保持独立 schema/数据库，不再出现“BFF + Gateway 两个默认 `Database` 合并”的冲突。

### 8.2 多副本

V1 单请求 SSE + 无恢复：

- BFF 可以无状态多副本；
- Agent 可以多副本，但不再依赖 `SessionHub` 给客户端续流；
- 流断就是中断，不跨副本恢复；
- 同一会话仍由 Agent 的会话闸保证单活动流。

这比“服务端持久化每个 token 并支持断线续流”简单得多。

### 8.3 配置

Agent 新增/接管：

```text
LLM_BASE_URL
LLM_API_KEY
LLM_FAST_MODEL / LLM_DEEP_MODEL
模型价格表
```

BFF 保留：

```text
用户 JWT / refresh token
账户 / 钱包 / 支付
钱包入账
```

---

## 9. V1 范围

做：

```text
单请求 SSE
文本流
工具开始/结束
引用（结束时发）
turn_end.usage / turn_end.billing
断开即取消
```

不做：

```text
断线恢复
Last-Event-ID
事件回放
steer
HITL / 审批
附件
thinking 流
模型选择
搜索开关
异步任务
Agent → BFF 计费回边
```

---

## 10. 当前剩余验证

1. 真实微信商户/支付宝商户联调：下单、支付回调、退款、退款回查；前置条件和验收
   清单见 [`payment-real-account-integration.md`](payment-real-account-integration.md)。
2. 生产域名/证书/公网链路验收；本机 Nginx/TLS/HTTP2/SSE 配置与真实 BFF+stub Agent
   已验证，真实 Cloud/Agent 与公网 CDN/WAF 仍未覆盖。
3. 企业微信/钉钉/飞书有效凭据的真实 Webhook 成功投递；通用 HTTPS/HMAC 与真实
   错误码判定已验证。
4. Cloud full 诊断性能优化与发布门禁：功能已跑通，性能待后续复测和行为批准；
   基线记录见 [`cloud-diagnosis-performance-baseline-2026-12-11.md`](cloud-diagnosis-performance-baseline-2026-12-11.md)。

新 BFF V9 已收口为唯一 baseline（V1–V8 删除）；V5 数据、旧 V9 和空 schema
均已实跑通过，原用户/账单保留；记录见
[`bff-v9-baseline-2026-12-11.md`](bff-v9-baseline-2026-12-11.md)。

新 BFF + cloud Agent + PostgreSQL + Qwen4/usage 桩真实进程 E2E 已完成，
覆盖登录、`/bff/v1/chat/stream`、钱包、充值、退款和 usage 扣费；详见
[`bff-cloud-e2e-2026-12-11.md`](bff-cloud-e2e-2026-12-11.md)。

## 11. 文档关系

| 文档 | 用途 |
|---|---|
| `docs/architecture.md` | 目标架构（本文） |
| `docs/bff-agent-chat-contract.md` | BFF → Agent 聊天与账单接口 |
| `docs/payment-real-account-integration.md` | 真实微信/支付宝账号联调前置条件与验收 |
| `deploy/nginx/README.md` | Nginx SSE 入口配置与验证 |

旧的 `Token Gateway` 独立设计、`BFF 持有 provider key`、`BFF/Gateway 合并` 等过时文档已删除，不再保留在仓库中。
