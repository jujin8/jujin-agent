# jujin-bff

External multi-account BFF. It owns authentication, external App/UI contracts,
rate limiting, SSE proxying, aggregation and billing query adaptation.

It depends on contracts/HTTP only, not on `jujin-engine` or `jujin-cloud` Java
artifacts.

Status: independent JDK HTTP BFF skeleton implemented.

- entry: `com.jujin.bff.BffApplication`
- external prefix: `/bff/v1/`
- cloud internal prefix: `/internal/v1/`
- auth boundary: requires `X-BFF-Subject`
- config env: `BFF_PORT`, `JUJIN_CLOUD_BASE_URL`, `JUJIN_CLOUD_INTERNAL_TOKEN`
- no engine/cloud Java imports or dependencies
