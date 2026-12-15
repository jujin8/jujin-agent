# BFF 退款人工对账入口

> 状态：已实现（2026-12-11）。这是运营/值班用的内部端点，不是面向普通用户的
> 支付 API；生产环境应通过 Nginx/访问控制限制来源，并且只通过密钥调用。

## 端点

```text
POST /bff/v1/payments/refunds/reconcile
X-BFF-Refund-Reconcile-Secret: <BFF_REFUND_RECONCILE_SECRET>
Content-Type: application/json
```

配置 `BFF_REFUND_RECONCILE_SECRET`（至少 32 字符）。未配置或过短时端点返回
`503 REFUND_RECONCILE_DISABLED`；密钥错误返回 `401 UNAUTHORIZED`。

## 两种用法

### 1. 查询渠道退款状态

```json
{"topupId":"topup_..."}
```

或：

```json
{"refundRef":"refund_..."}
```

BFF 调用对应支付渠道的退款查询：

- `SUCCESS`：`REFUNDING -> REFUNDED`
- `FAILED`（含微信 `CLOSED`/`ABNORMAL`）：退回已扣钱包金额，`REFUNDING -> PAID`
- `PROCESSING`/空：保持 `REFUNDING`，安排下一次后台回查
- `NOT_FOUND`（渠道无此退款单，例如扣款提交后、渠道请求前崩溃）：手工查询保持
  `REFUNDING` 并安排后台回查；后台对账连续两次查无退款单后按 `FAILED` 回退 `PAID`
  并退回钱包（渠道退款单以 `refundRef` 幂等，若实际已受理后续仍会收敛到 `REFUNDED`）
- 渠道未配置/不可用：返回 `503 REFUND_PROVIDER_UNAVAILABLE`
- 订单不在退款中：返回 `409 REFUND_NOT_PENDING`

### 2. 人工核实后显式确认

渠道后台查不到或查询接口不可用时，运营在渠道后台确认结果后可以显式传状态：

```json
{"topupId":"topup_...","status":"SUCCESS"}
```

```json
{"refundRef":"refund_...","status":"FAILED"}
```

`status` 只接受 `SUCCESS`/`FAILED`，其他值返回 `400 INVALID_REFUND_STATUS`。
这是高权限操作，必须由内部密钥保护；服务会记录
`manual refund reconcile` 日志，包含订单、退款号、动作和结果。

## 边界

- 该端点不会创建退款；退款仍从 `POST /bff/v1/wallet/topups/{topupId}/refund` 发起；
- `FAILED` 会执行与渠道回调相同的钱包退回逻辑，重复调用幂等；
- 查询路径不会覆盖渠道返回的 `PROCESSING`，避免把未完成退款误标成功；
- 后台对账对查无退款单（`NOT_FOUND`）有宽限期（前两次仅退避），超过后才回退钱包；
- 支付宝退款查询使用 `alipay.trade.fastpay.refund.query`（`out_trade_no` +
  `out_request_no`），微信使用 `queryByOutRefundNo`，查无记录映射为 `NOT_FOUND`；
- 端点不属于 `external-app.openapi.json` 的普通客户端契约，不加入 `BffRoutes`。
