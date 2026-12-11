# Nginx/TLS/SSE 与 Webhook 验收记录（2026-12-11）

## 结论

- **Nginx/TLS/SSE 生产配置主线通过**：入口已从旧 `/v1` 切到 `/bff/v1`，聊天 SSE 为
  `POST /bff/v1/chat/stream`；自签 TLS + HTTP/2 + 真实 BFF + stub Agent 经 Nginx
  逐帧收到 SSE，旧 `/v1` 与 `/internal` 均为 404。
- **Webhook 修复通过真实验证**：通用外部 HTTPS receiver 投递成功且 HMAC 可复算；
  企业微信/钉钉/飞书用无效 token 获取真实 `200 + errcode/code != 0` 响应后，均已
  正确判为 `FAILED`，不再误报 `SENT`。
- **仍未完成**：真实公网域名/证书、真实 Cloud/Agent 业务流、企业微信/钉钉/飞书的
  有效凭据成功投递。下列结果不能替代这些验收。

## Nginx / TLS / SSE

配置：`deploy/nginx/jujin.conf`

```text
对外路径        /bff/v1/**；聊天 SSE POST /bff/v1/chat/stream
旧路径          /v1、/v1/** => 404
内部路径        /internal、/internal/** => 404
探针            /healthz、/readyz、/meta 代理 BFF；/meta/health => 404
TLS             TLSv1.2 / TLSv1.3；HTTP/2
SSE             proxy_buffering/cache/gzip/request_buffering off，
                proxy_next_upstream off，3600s 读写超时，X-Accel-Buffering: no
HTTP/2 兼容     listen 443 ssl http2（nginx 1.24 与 1.25+ 均可装载）
/readyz         limit_req 2r/s，burst=5 nodelay（探针专用）
```

验证结果：

- `bash scripts/smoke-nginx.sh` 通过；SSE 两帧间隔 **0.502s**，不是一次性返回；
- HTTP/2 实际协商为 `2`；TLSv1.2/1.3 可协商，TLSv1.1 被拒；
- 支付回调经 `/bff/v1/payments/callback` 返回 stub 204，证明未被窄 location 抢走；
- `GET /bff/v1/sessions/{id}/events` 有独立 SSE location：不缓冲、长超时、
  `proxy_next_upstream off`；stub 返回 `text/event-stream` 且不落 SPA；
- `/readyz` 边缘限流实测：12 次快速请求 → 6×200 后 6×503，停 2s 恢复 200；
  同一时刻 `/healthz` 8 次全部 200；
- `/readyz` 的 BFF 结果有 1 秒缓存，重复探针不会每次都新建 PostgreSQL 连接；
- 真实 BFF jar + 临时 PostgreSQL + stub Agent：直连 BFF `/readyz` 200；经 Nginx
  未带 token 的聊天为 401；带 JWT 的 SSE 为 200、`text/event-stream`、
  `X-Accel-Buffering: no`、两帧间隔约 **0.502s**；stub Agent 收到内部
  `/internal/v1/chat/stream` 与同一 `X-Request-Id`。

未覆盖：

- 真实域名、证书链/OCSP/HSTS、公网链路、CDN/WAF 缓冲；
- 真实 Cloud/Agent 的模型输出与计费；
- 生产 PostgreSQL 数据与迁移；
- 双 BFF/双 Agent 真实多副本。

## Webhook

实现：`jujin-bff/src/main/java/com/jujin/bff/billing/BffWebhookAlertSender.java`

- 企业微信/钉钉解析 `errcode`，飞书/Lark 解析 `code`；HTTP 2xx 但非 0 返回
  `FAILED`，detail 带错误码与 `errmsg/msg`，由 `BffBillAlertService` 进入退避重试；
- 通用 receiver 仍只看 HTTP 2xx；空 URL 返回 `SKIPPED`；
- 非法 URL/协议/缺少主机返回 `FAILED`，不抛异常；
- 失败 detail 不再包含完整 URL 的 query/path；对厂商 `errmsg/msg`、非 2xx body 和
  异常消息再做 `key/token/secret` 参数打码，避免 webhook key/token 落库；
- 支持 `BFF_ALERT_WEBHOOK_VENDOR=wechat|dingtalk|feishu|generic` 覆盖 host 判定
  （反代域名场景）；默认按 host 自动识别。

真实验证：

| 场景 | 结果 |
|---|---|
| webhook.site 临时外部 HTTPS receiver | `SENT`，约 1.2–1.9s；body 字段完整 |
| 收到请求的 HMAC | 本地用同一 secret 重算 `X-JJ-Alert-Signature`，逐字节一致 |
| httpbin.org/post | `SENT` |
| 企业微信无效 key | 真实 HTTP 200 + `errcode=93000` → `FAILED`，detail 含 93000/errmsg |
| 钉钉无效 token | 真实 HTTP 200 + `errcode=300005` → `FAILED` |
| 飞书无效 hook | 真实 HTTP 200 + `code=19001` → `FAILED` |
| 非法 URL / 不可达主机 | `FAILED`，无异常/无凭据泄漏 |
| 未配置 URL | `SKIPPED` |

单测：`BffWebhookAlertSenderTest` 20 个用例通过（含厂商 200+非 0、0、通用 2xx、
非 2xx、非法 URL、URL 脱敏、显式 vendor 覆盖）。

未覆盖：

- 企业微信/钉钉/飞书**有效凭据**的真实成功投递、消息可见性、厂商限流；
- 钉钉 timestamp/sign 被真实服务器接受；
- 厂商返回 2xx 但缺少 `errcode/code` 或非数字时仍按 2xx 成功（设计上无法判定）；
- `BffBillAlertService` 的 FAILED→退避重试只做代码核对，未在真实厂商端到端跑。
