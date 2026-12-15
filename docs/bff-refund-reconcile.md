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
  `REFUNDING` 并安排后台回查；后台对账前两次查无退款单只做退避，之后使用**原
  `refundRef`、原金额与持久化的原始退款原因**重发退款（微信 `out_refund_no` /
  支付宝 `out_request_no` 为渠道幂等键，不生成新退款号）：
  - 重发 `SUCCESS`：`REFUNDING -> REFUNDED`；
  - 重发 `PROCESSING`/空/未知：保持 `REFUNDING`，累计 `refund_reissue_attempts`
    并继续退避回查/重发（不设硬上限）；
  - 重发明确 `FAILED`：退回已扣钱包金额，`REFUNDING -> PAID`；
  - 重发抛网络超时/5xx/系统错误等未知异常：保持 `REFUNDING` 且**不回退钱包**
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
- 初始退款遇到网络超时/5xx/系统错误等结果未知时保持 `REFUNDING` 并返回当前订单
  （HTTP 200），由后台对账继续查询/重发；只有渠道明确拒绝/`FAILED` 才回退 `PAID`
  并退回钱包；
- 后台对账对查无退款单（`NOT_FOUND`）前两次仅退避，超过宽限期后按原 `refundRef`
  重发；重发成功/失败也保留 `refund_reissue_attempts` 审计计数；
- 支付宝退款查询使用 `alipay.trade.fastpay.refund.query`（`out_trade_no` +
  `out_request_no`），微信使用 `queryByOutRefundNo`，查无记录映射为 `NOT_FOUND`；
  支付宝 `alipay.trade.refund` 的业务失败返回 `FAILED`，系统繁忙（`20000` /
  `SYSTEM_ERROR` 等）按结果未知抛错；
- 端点不属于 `external-app.openapi.json` 的普通客户端契约，不加入 `BffRoutes`。
