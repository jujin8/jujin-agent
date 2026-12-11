# 新 BFF + Cloud + PostgreSQL 真实进程 E2E（2026-12-11）

## 结论

新 BFF 已和 cloud Agent、PostgreSQL、Qwen4 真实进程跑通：

- BFF 登录；
- BFF → Cloud `/internal/v1/chat/stream` 的 SSE 聊天；
- 充值订单支付回调入账；
- 充值订单原路退款。

## 环境

```text
BFF             :18180  (jujin-bff/target/classes + 依赖 classpath)
Cloud Agent     :18182  (cloud-http/target/classes + 依赖 classpath)
PostgreSQL      :127.0.0.1:5432/jujin8
Cloud schema    :临时 cloud_e2e_<stamp>
BFF schema      :临时 bff_e2e_<stamp>
LLM             :http://127.0.0.1:8000/v1
Model           :unsloth/Qwen4-35B-A3B-GGUF:UD-Q4_K_M
```

Cloud 与 BFF 使用独立的临时 schema；E2E 结束后两个进程停止、schema DROP。

## 步骤与结果

### 登录

```http
POST /bff/v1/auth/login
{"username":"alice","password":"secret-1"}
```

结果：200，取得 access token，account=`acct-e2e`。

### 钱包与聊天

1. 创建 10 CNY 充值订单；
2. 使用 generic HMAC 支付回调标记 PAID；
3. 钱包余额变为 **10.00000000**；
4. 调用：

```http
POST /bff/v1/chat/stream
Accept: text/event-stream
X-Agent-Protocol: 1

{"message":"请只回复：BFF E2E OK","sessionId":"e2e-main"}
```

结果：HTTP 200，收到完整 `turn_start`、`content_block_delta`、`turn_end`；
拼接文本为 `BFF E2E OK`。

> Qwen4 本次响应未返回 usage（`turn_end.usage=null`），因此这轮没有产生可扣账单；
> 这不影响聊天流 E2E，但账单扣费需要另用带 usage 的 provider/桩验证。

### 充值退款

1. 创建 1 CNY 充值订单并支付；
2. 调用：

```http
POST /bff/v1/wallet/topups/{topupId}/refund
{"reason":"e2e"}
```

结果：200，状态 `REFUNDED`，返回 `refundRef`、`refundedAt`；
钱包余额回到 **10.00000000**。

本次使用 generic 回调，未连接真实微信/支付宝商户。

## 补充：usage 结算

Qwen4 不返回 usage，改用本地 OpenAI 兼容桩（固定 `stub-model`、
输入 100 / 输出 20 tokens、价格 1/2 CNY per 1M）复跑：

```text
turn_end usage  = input 100 / output 20
turn_end billing = CNY 0.00014000
BFF bill         = t_... SETTLED
wallet           = 10.00000000 -> 9.99986000
```

BFF Proxy 已调整为**在向下游发送 EOF 前完成 `settleTurn`**；客户端收到流结束后立即
查询账单/钱包就能看到 SETTLED，不依赖异步 `finally` 的竞态。
新增 `BffProxyTest#streamBillingIsSettledBeforeTheClientSeesEof` 钉住该顺序。
