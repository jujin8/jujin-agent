# 支付真实账号联调清单

> 状态：**未完成**（截至 2026-12-11）。本机没有支付宝沙箱/微信商户凭据，也没有
> 公网 HTTPS 回调地址。本文只记录联调前置条件、步骤和验收口径，不代表已经接通
> 真实渠道。
>
> 已完成的本地 Alipay SDK 签名桩见
> [`payment-alipay-signature-test-2026-12-11.md`](payment-alipay-signature-test-2026-12-11.md)。

## 0. 待办清单（执行顺序）

> 负责人：dzb。当前全部未完成；没有真实渠道回调记录前，不得把真实支付联调标记为完成。
> 建议先做支付宝沙箱；微信 API v3 需要真实测试商户，不能假设有公开沙箱。

### 0.1 凭据与外部条件

- [ ] **选择渠道**：支付宝沙箱优先；微信需准备真实测试商户。
- [ ] **支付宝凭据**：沙箱 appId、应用私钥、支付宝公钥（不是应用公钥）、
      沙箱网关地址、公网 `BFF_ALIPAY_NOTIFY_URL`。
- [ ] **微信凭据**：商户号 `mchid`、AppID、商户证书序列号、商户私钥文件路径、
      API v3 key、公网支付回调 URL、公网退款回调 URL。
- [ ] **公网回调入口**：测试域名 + 有效 HTTPS 证书；Nginx 只暴露 BFF；
      回调路径为 `/bff/v1/payments/callback/{provider}`，微信退款回调为
      `/bff/v1/payments/refund/callback/wechat`。
- [ ] **渠道侧配置**：把上述 `https://` 回调地址登记到渠道后台；不要登记 HTTP
      地址（301 可能把 POST 变成 GET）。
- [ ] **测试付款人**：支付宝沙箱买家账号或微信测试付款账号；能完成扫码/支付。
- [ ] **网络与权限**：BFF 能出网访问渠道网关；渠道能访问公网回调域名；
      具备渠道商户后台/退款权限；凭据放入 secret 管理，不进入仓库/日志。
- [ ] **测试配置**：`BFF_RECONCILE_INTERVAL_SECONDS=10`、退款时间窗和限额按测试环境设置；
      provider 回调不使用 `BFF_PAYMENT_CALLBACK_SECRET`，不要混淆。

### 0.2 验证步骤

- [ ] **1. BFF 启动与渠道启用**：配置凭据后启动 BFF；创建
      `provider=alipay`/`wechat` 充值单，确认返回二维码/支付链接，而不是
      `PAYMENT_PROVIDER_DISABLED`。
- [ ] **2. 回调入口可达**：从公网访问 `/healthz` 和回调路径；确认 TLS 证书、
      Nginx 不缓冲、请求体不被截断，且 `/internal/**` 仍为 404。
- [ ] **3. 支付成功**：用测试付款人完成真实支付；渠道回调到达 BFF；确认
      `bff_topup.status=PENDING→PAID`，`bff_wallet` 只增加订单金额一次，
      `provider_ref` 有值。
- [ ] **4. 支付幂等**：让渠道重发同一通知（或重放捕获的签名请求）；确认钱包
      不再增加、订单仍为 PAID。
- [ ] **5. 支付拒绝路径**：错误签名、错误 `app_id`/`mchid`、通知金额与订单金额
      不一致，均返回失败；订单保持 PENDING、钱包不变。
- [ ] **6. 退款成功**：对已支付充值单发起退款；支付宝同步成功直接 `REFUNDED`；
      微信若 `PROCESSING`，验证退款回调或主动查询推进到 `REFUNDED`；
      钱包扣回金额且 `refundRef/refundedAt` 正确。
- [ ] **7. 退款失败/幂等**：退款失败退回钱包并恢复 PAID；重复退款不重复扣款；
      余额不足返回 409 且不留下半完成状态。
- [ ] **8. 后台对账/重启**：缩短对账间隔，验证超时账单、退款回查和 BFF 重启后的
      状态收敛；必要时用
      [`bff-refund-reconcile.md`](bff-refund-reconcile.md) 的人工对账入口。
- [ ] **9. 留证**：记录日期、渠道、测试商户/沙箱标识（不写密钥）、回调 HTTP 状态、
      订单/钱包/退款前后状态、失败与重试日志；追加到本文第 6 节。

### 0.3 完成标准

- [ ] 支付成功、重复通知、金额/渠道身份拒绝、退款成功、退款失败、退款幂等
      六条路径都有真实渠道证据；
- [ ] 支付宝沙箱或微信测试商户的 **有效凭据** 成功投递已跑通；
- [ ] 没有把本地签名桩、无效 token 或自建 receiver 的结果冒充真实渠道验收。

未满足以上条件时，该 P0 项保持阻塞。

## 1. 选哪条路径

| 路径 | 可行性 | 需要什么 | 说明 |
|---|---|---|---|
| 支付宝沙箱 | 推荐优先 | 沙箱 appId、应用私钥、支付宝公钥、公网 notify URL | 支付宝退款是同步接口，没有异步退款回调；适合先打通下单/支付通知/退款 |
| 微信支付 API v3 商户测试 | 需要真实测试商户 | 商户号、AppID、证书序列号、商户私钥、API v3 key、公网回调 URL | 微信 API v3 没有公开沙箱；退款回调走 `/bff/v1/payments/refund/callback/wechat` |

两者都要求回调地址能被渠道服务器访问，不能使用 `127.0.0.1`。建议先在测试域名
后面挂 Nginx，只暴露 BFF 的支付回调路径，不要把 Agent 暴露到公网。

## 2. 凭据与环境变量

### 支付宝

```bash
export BFF_ALIPAY_APP_ID='<沙箱 appId>'
export BFF_ALIPAY_PRIVATE_KEY='<应用私钥；按 SDK 要求，通常为无 PEM 头的 Base64 PKCS8>'
export BFF_ALIPAY_PUBLIC_KEY='<支付宝公钥，不是应用公钥>'
export BFF_ALIPAY_GATEWAY='https://openapi-sandbox.dl.alipaydev.com/gateway.do'
export BFF_ALIPAY_NOTIFY_URL='https://<test-host>/bff/v1/payments/callback/alipay'
```

`BFF_ALIPAY_GATEWAY` 以支付宝沙箱控制台当前显示的地址为准；生产环境改回
`https://openapi.alipay.com/gateway.do`。

### 微信支付

```bash
export BFF_WECHAT_MCH_ID='<商户号>'
export BFF_WECHAT_APP_ID='<AppID>'
export BFF_WECHAT_SERIAL_NO='<商户证书序列号>'
export BFF_WECHAT_PRIVATE_KEY_PATH='<apiclient_key.pem 路径>'
export BFF_WECHAT_API_V3_KEY='<32 字节 API v3 key>'
export BFF_WECHAT_NOTIFY_URL='https://<test-host>/bff/v1/payments/callback/wechat'
export BFF_WECHAT_REFUND_NOTIFY_URL='https://<test-host>/bff/v1/payments/refund/callback/wechat'
```

### 与渠道无关

```bash
# 通用 HMAC 回调仍可独立测试；provider 回调不使用这个 secret。
export BFF_PAYMENT_CALLBACK_SECRET='<32+ 字符随机值>'
# 退款/账单后台对账；联调时建议缩短到 10–30 秒。
export BFF_RECONCILE_INTERVAL_SECONDS=10
export BFF_REFUND_WINDOW_HOURS=24
export BFF_REFUND_AUTO_APPROVE_LIMIT='10.00'
```

凭据只放部署环境的 secret 管理，不写入仓库、文档、日志或聊天记录。

## 3. 联调前必须确认的代码校验

本地签名桩已覆盖验签、幂等、渠道身份与金额一致性；下列前两项已在代码中实现并有
拒绝测试，但真实渠道联调仍要逐项确认（本地桩通过不等于真实链路通过）：

1. **渠道身份（已实现）**：支付宝通知的 `app_id` 必须等于 `BFF_ALIPAY_APP_ID`，
   缺失/不符返回 `401 ALIPAY_APP_ID_MISMATCH`；微信回调的 `mchid`/`appid` 必须
   与 `BFF_WECHAT_MCH_ID`/`BFF_WECHAT_APP_ID` 一致，缺失/不符返回
   `401 WECHAT_MERCHANT_MISMATCH`（均在验签/解密之后校验）。防止拿同一套密钥的
   另一应用通知串单。
2. **金额一致性（已实现）**：provider 回调把渠道通知金额传入
   `BffTopupService.markPaid(topupId, providerRef, notifiedAmount)`；PENDING 订单
   的 `notifiedAmount` 必须与 `bff_topup.amount` `compareTo == 0`，否则
   `400 PAYMENT_AMOUNT_MISMATCH`，订单保持 PENDING、钱包不变。generic HMAC 回调
   的 PAID 通知也必须携带 `amount`，缺失返回 `400 INVALID_REQUEST`。
3. **订单状态**：只允许 `PENDING` 充值单被支付通知推进；已退款/已关闭订单不能
   被重放通知重新入账。
4. **回调幂等**：支付回调依赖 `BffTopupService.markPaid` 的幂等；退款回调依赖
   `bff_payment_event` 的 `provider+event_id` 账本。真实渠道的重复通知都要实测。
5. **退款对账**：微信退款回调可能先于/晚于主动查询到达，必须验证
   `REFUNDING → REFUNDED` 与失败退回钱包两条路径；支付宝退款是同步响应，
   不发送退款回调。

## 4. 验收场景

### 4.1 支付

- [ ] 创建 `provider=alipay` / `provider=wechat` 的充值单，返回二维码或支付链接；
- [ ] 用沙箱/测试商户完成真实支付；
- [ ] 渠道回调到达 BFF，验签通过，订单 `PENDING → PAID`，钱包只入账一次；
- [ ] 重放同一回调，钱包余额不变；
- [ ] 伪造签名、错误 `app_id`/`mchid`、金额不符，均被拒绝；
- [ ] 支付成功后查询 `/bff/v1/wallet/topups` 和 `/bff/v1/wallet`，金额/状态一致。

### 4.2 退款

- [ ] 对已支付充值单发起退款，状态进入 `REFUNDING`；
- [ ] 支付宝同步退款成功 → `REFUNDED`，钱包扣回对应金额；
- [ ] 微信退款先返回 `PROCESSING`，回调/主动查询后 → `REFUNDED`；
- [ ] 重复退款请求幂等，不重复扣钱包；
- [ ] 渠道退款失败，钱包退回并恢复 `PAID`；
- [ ] 余额不足时返回 409，不留下半完成状态。

### 4.3 运营与故障

- [ ] BFF 重启/渠道回调重试后，订单仍能收敛到终态；
- [ ] 对账任务能处理超时账单与退款；
- [ ] 支付回调时间戳超窗被拒绝；
- [ ] 告警 Webhook 在真实超时账单上投递成功；
- [ ] Nginx 对回调路径不缓冲、不截断请求体，HTTPS 证书链正确。

## 5. 人工对账

后台对账会主动查询渠道退款状态：支付宝走 `alipay.trade.fastpay.refund.query`，
微信走 `queryByOutRefundNo`；渠道查无退款单（扣款提交后、渠道调用前崩溃）在宽限期后
使用原 `refundRef` 重发（渠道幂等键，不生成新退款号）；网络超时/5xx/系统错误等结果
未知时保持 `REFUNDING` 继续回查，只有渠道明确失败才回退 `PAID` 并退回钱包。真实联调
时需验证同 `out_refund_no` / `out_request_no` 重发的幂等行为。退款查询接口不可用或后台回查长期不收敛时，使用内部密钥保护的
[`POST /bff/v1/payments/refunds/reconcile`](bff-refund-reconcile.md) 按订单或退款号查询；
必要时由运营在渠道后台核实后显式确认 `SUCCESS`/`FAILED`。真实联调时要验证这条人工
路径不会绕过钱包退回语义。

## 6. 记录要求

真实联调完成后，在本文件追加：

- 联调日期、渠道、沙箱/测试商户标识（不写密钥）；
- 实际回调请求的关键字段和响应码；
- 订单/钱包/退款状态变化；
- 失败与重试记录；
- 仍未覆盖的渠道能力。

没有真实渠道回调记录时，不得把“真实支付联调”标记为完成。
