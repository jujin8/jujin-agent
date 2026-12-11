# 支付宝签名桩联调记录（2026-12-11）

## 结论

本机没有支付宝沙箱/微信商户凭据，也没有公网回调地址，因此本轮不声称完成真实网关
联调。作为替代，使用**官方 Alipay SDK + 真实 RSA2 签名**在本地启动真实 BFF 和
PostgreSQL，验证了支付宝异步通知的验签、入账和幂等路径；退款请求则通过 SDK 客户端
桩验证请求字段和失败映射。

## 支付回调

测试：`jujin-bff/src/test/java/com/jujin/bff/BffAlipayCallbackTest.java`

流程：

1. 生成 RSA 2048 密钥对，配置 `BFF_ALIPAY_APP_ID` / `BFF_ALIPAY_PRIVATE_KEY` /
   `BFF_ALIPAY_PUBLIC_KEY`，不访问真实网关。
2. 启动真实 BFF + PostgreSQL，登录并创建 `PENDING` 充值单。
3. 用 `AlipaySignature.rsaSign` 对异步通知参数做 RSA2 签名，POST 到
   `/bff/v1/payments/callback/alipay`。
4. BFF 用 `AlipaySignature.rsaCheckV1` 验签，订单变为 `PAID`，钱包入账 5.00。
5. 重放同一签名通知：返回 `success`，钱包仍为 5.00，不重复入账。
6. 篡改 `total_amount`：验签失败，返回 400 `failure`，钱包不变。

## 退款

测试：`jujin-bff/src/test/java/com/jujin/bff/billing/payment/BffAlipayProviderTest.java`

- `BffAlipayProvider.refund` 使用官方 `AlipayTradeRefundRequest`，断言
  `out_trade_no` / `out_request_no` / `refund_amount` 正确传给 SDK。
- SDK 成功响应映射为 `RefundResult(status=SUCCESS)`。
- SDK 业务失败响应映射为 `BffPaymentException`（502 `ALIPAY_REFUND_FAILED`）。

支付宝退款是同步接口，`verifyRefund` 明确返回 400
`ALIPAY_REFUND_CALLBACK_UNSUPPORTED`；退款回调异步流程只适用于微信。

## 还没覆盖

- 支付宝沙箱网关的下单、扫码支付、真实异步通知投递、真实退款；
- 微信支付 API v3 商户联调；
- 公网 HTTPS 回调、证书轮换和渠道重试策略。

要完成真实联调，需要支付宝沙箱的 appId、应用私钥、支付宝公钥和可公网访问的
notify URL；或微信商户 API v3 商户号、证书序列号、私钥、API v3 key 和公网回调 URL。
前置条件、环境变量、回调路径和验收场景已整理到
[`payment-real-account-integration.md`](payment-real-account-integration.md)。
