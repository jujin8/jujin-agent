# jujin-bff

External multi-account BFF. It owns authentication, external App/UI contracts,
rate limiting, SSE proxying, aggregation and billing query adaptation.

It depends on contracts/HTTP only, not on `jujin-engine` or `jujin-cloud` Java
artifacts.

Status: independent JDK HTTP BFF with signed user JWT, short-lived internal JWT,
rate limiting and streaming SSE proxy.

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
- no engine/cloud Java imports or dependencies
