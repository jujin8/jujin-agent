# jujin-bff

**API-only boundary:** BFF 只提供 JSON/SSE API 与支付回调，不包含任何运维/用户操作 UI、静态页面或 HTML 路由。

External multi-account BFF. It owns authentication, external App/UI contracts,
rate limiting, SSE proxying, wallet/billing adaptation and payment callbacks. Aggregation is not implemented yet.

It depends on contracts/HTTP only, not on `jujin-engine` or `jujin-cloud` Java
artifacts.

Package layout:

```text
com.jujin.bff.http        application/runtime/routes
com.jujin.bff.auth        auth service
com.jujin.bff.wallet      topup service
com.jujin.bff.billing     billing/refund/SSE settlement
com.jujin.bff.security    JWT/password/signature primitives
com.jujin.bff.json        response JSON helpers
com.jujin.bff.model       BFF records
com.jujin.bff.port        store ports
com.jujin.bff.storage     PostgreSQL storage
```

Status: independent JDK HTTP BFF with user login, refresh-token rotation,
signed user JWT, short-lived internal JWT, per-process account rate limiting and
streaming SSE proxy. It models one account per user by product decision; account switching is out of scope.

- entry: `com.jujin.bff.http.BffApplication`
- discovery: public `GET /meta` HostProfile (cloud capabilities/auth/SSE)
- authenticated SSE: `GET /bff/v1/sessions/{id}/events` (documented external contract)
- http runtime: `BffHttpRouter` (routing) + `BffProxy` (Cloud/SSE proxy)
- health: `/healthz` 仅 liveness；`/readyz` 检查 PostgreSQL 可连接（不可用返回 503）
- external prefix: `/bff/v1/`
- cloud internal prefix: `/internal/v1/`
- auth boundary: verifies `Authorization: Bearer <user JWT>` (HS256) and mints a
  short-lived internal JWT for Cloud; `X-BFF-Subject` is not trusted
- config env:
  - `BFF_PORT` (default 8081)
  - `BFF_AGENT_URL` (fallback `JUJIN_CLOUD_BASE_URL`)
  - `BFF_USER_JWT_SECRET` / `BFF_USER_JWT_ISSUER` / `BFF_USER_JWT_AUDIENCE`
  - `BFF_AGENT_JWT_SECRET` / `BFF_AGENT_JWT_ISSUER` / `BFF_AGENT_JWT_AUDIENCE`
  - `BFF_RATE_LIMIT_PER_MINUTE` (default 120; 0 disables)
  - `BFF_UPSTREAM_TIMEOUT_SECONDS` (default 600)
  - `BFF_ACCESS_TOKEN_TTL_SECONDS` (default 900)
  - `BFF_REFRESH_TOKEN_TTL_SECONDS` (default 2592000)
  - `BFF_REFRESH_TOKEN_CLEANUP_INTERVAL_SECONDS` (default 3600；0 关闭过期 token 清理)
  - `BFF_LOGIN_RATE_LIMIT_PER_MINUTE` (default 10，按用户名限流；多副本共享 PG 计数)
  - `BFF_PAYMENT_URL` (充值页面/支付网关 URL，可选)
  - `BFF_PAYMENT_CALLBACK_SECRET` (支付回调 HMAC 密钥，至少 32 字符)
  - `BFF_RECONCILE_INTERVAL_SECONDS` (默认 60；0 关闭后台对账)
  - `BFF_PAYMENT_EVENT_RETENTION_DAYS` (默认 90；只清理已处理的回调事件，0 关闭)
  - `BFF_PAYMENT_CALLBACK_TOLERANCE_SECONDS` (默认 300，回调重放窗口)
  - `BFF_ALERT_WEBHOOK_URL` / `BFF_ALERT_WEBHOOK_SECRET`（账单超时告警；未配置只记日志）
  - `BFF_ALERT_WEBHOOK_VENDOR`（可选：auto/wechat/dingtalk/feishu/generic；反代域名时显式指定厂商）
  - `BFF_BILL_RECONCILE_TIMEOUT_MINUTES`（默认 60，超时后转 TIMEOUT 并排告警）
  - `BFF_WECHAT_MCH_ID` / `BFF_WECHAT_APP_ID` / `BFF_WECHAT_SERIAL_NO` /
    `BFF_WECHAT_PRIVATE_KEY_PATH` / `BFF_WECHAT_API_V3_KEY` / `BFF_WECHAT_NOTIFY_URL`
    （微信支付 API v3；全部配置后才启用）
  - `BFF_ALIPAY_APP_ID` / `BFF_ALIPAY_PRIVATE_KEY` / `BFF_ALIPAY_PUBLIC_KEY` /
    `BFF_ALIPAY_GATEWAY` / `BFF_ALIPAY_NOTIFY_URL`（支付宝当面付）
  - `BFF_REFUND_WINDOW_HOURS` (默认 24；0 关闭时间窗)
  - `BFF_REFUND_RECONCILE_SECRET` (至少 32 字符；开启退款人工对账端点)
  - `BFF_REFUND_AUTO_APPROVE_LIMIT` (默认 10.00 CNY)
  - `BFF_REFUND_APPROVAL_SECRET` (高金额退款审批 HMAC 密钥，至少 32 字符)
  - `BFF_DB_URL` / `BFF_DB_USERNAME` / `BFF_DB_PASSWORD` (必填)
  - `BFF_BOOTSTRAP_USER` / `BFF_BOOTSTRAP_PASSWORD` / `BFF_BOOTSTRAP_ACCOUNT`
    (仅空用户表首次启动用；生产由用户/运维预置 bff_user)
- maintenance 观测日志：
  - 对账：`[bff] maintenance event=reconcile durationMs=... checked=... settled=... failed=... pending=...`
  - 清理（`BFF_REFRESH_TOKEN_CLEANUP_INTERVAL_SECONDS`）：
    `[bff] maintenance event=cleanup durationMs=... refreshPurged=... loginWindowsPurged=... loginRateLimited=... loginRateUnavailable=... cleanupFailures=...`

- auth endpoints:
  - `POST /bff/v1/auth/login` `{username,password}` → access + refresh token
  - `POST /bff/v1/auth/refresh` `{refreshToken}` → 轮换后的新 access/refresh
  - `POST /bff/v1/auth/logout` `{refreshToken}` → 撤销
  - `GET /bff/v1/auth/me` `Authorization: Bearer <accessToken>` → 当前用户资料
- wallet/billing read models:
  - `GET /bff/v1/wallet`
  - `GET /bff/v1/wallet/transactions?limit=20`
  - `GET /bff/v1/bills?limit=20`
  - `GET/POST /bff/v1/wallet/topups`：创建/查询充值订单（创建不直接加余额）
  - `POST /bff/v1/bills/{billId}/refund`：对已结算账单退款；超过自动额度需要
    `X-BFF-Refund-Approval` 审批签名
  - `POST /bff/v1/payments/callback`：通用 HMAC 回调（timestamp + body，默认 300s 重放窗口），推进 PAID/FAILED
  - `POST /bff/v1/payments/callback/{provider}`：微信/支付宝渠道回调；微信 API v3 验签、支付宝 RSA2 验签
  - `POST /bff/v1/payments/refund/callback/{provider}`：微信退款异步通知，推进 REFUNDED 或回退 PAID；
    校验 `Wechatpay-Timestamp` 重放窗口，并以 `provider + event_id` 持久化去重
  - `POST /bff/v1/billing/reconcile`：立即重试当前账户 PENDING 账单
  - `POST /bff/v1/payments/refunds/reconcile`：内部密钥保护的退款人工对账；
    可查询渠道状态，或人工核实后显式确认 SUCCESS/FAILED（见 `docs/bff-refund-reconcile.md`）
  - 后台每 `BFF_RECONCILE_INTERVAL_SECONDS` 扫描全部账户到期账单；失败按
    30s/60s/120s… 退避，最多 5 次后置为 FAILED；超过
    `BFF_BILL_RECONCILE_TIMEOUT_MINUTES` 的 PENDING 转 TIMEOUT 并外发告警
  - SSE 的 `turn_end` 会触发 BFF 拉取 Cloud `turn_bill`、创建/结算账单并扣钱包
  - 钱包资金入账由充值订单回调驱动；`POST /bff/v1/wallet/topups` 只创建待支付订单，不直接增加余额
- **PostgreSQL 是唯一运行存储**：用户目录、钱包、账单、充值订单、refresh token
  全部使用 PostgreSQL 事务与唯一约束；启动时执行版本化迁移并自动建表
- `BffRuntime.close()` 会同时停止 HTTP、对账调度器并关闭存储；main 注册了
  JVM shutdown hook
- refresh token 只以 SHA-256 哈希存储于 PostgreSQL，轮换后旧 token 立即失效
- 用户密码以 PBKDF2-HMAC-SHA256 哈希保存，不存明文
- no engine/cloud Java imports or dependencies
