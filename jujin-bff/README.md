# jujin-bff

External multi-account BFF. It owns authentication, external App/UI contracts,
rate limiting, SSE proxying, aggregation and billing query adaptation.

It depends on contracts/HTTP only, not on `jujin-engine` or `jujin-cloud` Java
artifacts.

Status: independent JDK HTTP BFF with user login, refresh-token rotation,
signed user JWT, short-lived internal JWT, rate limiting and streaming SSE proxy.

- entry: `com.jujin.bff.BffApplication`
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
  - `BFF_DATA_DIR` (default `~/.jujin-bff`)
  - `BFF_USER_STORE` (default `<data>/users.properties`)
  - `BFF_REFRESH_STORE` (default `<data>/refresh-tokens.properties`)
  - `BFF_ACCESS_TOKEN_TTL_SECONDS` (default 900)
  - `BFF_REFRESH_TOKEN_TTL_SECONDS` (default 2592000)
  - `BFF_LOGIN_RATE_LIMIT_PER_MINUTE` (default 10，按用户名限流)
  - `BFF_WALLET_STORE` (default `<data>/wallet.properties`)
  - `BFF_BILL_STORE` (default `<data>/bills.properties`)
  - `BFF_BOOTSTRAP_USER` / `BFF_BOOTSTRAP_PASSWORD` / `BFF_BOOTSTRAP_ACCOUNT`
    (仅空用户库首次启动用；生产由用户/运维预置 users.properties)
- auth endpoints:
  - `POST /bff/v1/auth/login` `{username,password}` → access + refresh token
  - `POST /bff/v1/auth/refresh` `{refreshToken}` → 轮换后的新 access/refresh
  - `POST /bff/v1/auth/logout` `{refreshToken}` → 撤销
  - `GET /bff/v1/auth/me` `Authorization: Bearer <accessToken>` → 当前用户资料
- wallet/billing read models:
  - `GET /bff/v1/wallet`
  - `GET /bff/v1/wallet/transactions?limit=20`
  - `GET /bff/v1/bills?limit=20`
  - `POST /bff/v1/billing/reconcile`：重试当前账户 PENDING 账单
  - SSE 的 `turn_end` 会触发 BFF 拉取 Cloud `turn_bill`、创建/结算账单并扣钱包
  - 钱包资金入账/扣费目前由后续订单/计费流程驱动，尚无公开充值接口
- refresh token 只以 SHA-256 哈希落盘，轮换后旧 token 立即失效
- 用户密码以 PBKDF2-HMAC-SHA256 哈希保存，不存明文
- no engine/cloud Java imports or dependencies
