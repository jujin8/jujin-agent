# Nginx 入口配置

这是 **Nginx 配置的唯一真源**，`AGENTS.md` / `docs/deployment.md` 不再复制配置正文。

固定拓扑：

```text
浏览器 / App
 │ HTTPS
 ▼
Nginx（只暴露 BFF）
 │ /bff/v1/* → BFF
 ▼
BFF :8081
 │ agent JWT；BFF_AGENT_URL 固定指向 Agent
 ▼
Agent :8082（仅私网） → Provider
```

多副本先用静态 upstream；默认不启用 Fleet / 服务注册中心。
双 BFF + 双 Agent 的本地 LB 冒烟与配置见
[`deploy/multi-replica/README.md`](../multi-replica/README.md)。

## 安装

```bash
sudo cp deploy/nginx/jujin.conf /etc/nginx/conf.d/jujin.conf
sudo nginx -t
sudo nginx -s reload
```

按环境替换：

- `server_name` / 证书路径；
- `upstream jujin_bff` 的地址（多副本时追加 `server`）；
- 静态前端目录 `/srv/jujin/frontend`。

版本与 HTTP/2 写法：配置用 `listen 443 ssl http2;`，nginx **1.24（Ubuntu 24.04 自带）
与 1.25+ 都能直接装载**。1.25.1+ 会提示该写法已 deprecated（建议独立 `http2 on;`），
但功能正常；若要消除告警，可在确认全栈 nginx ≥1.25.1 后改成 `listen 443 ssl;` +
`http2 on;`，两种写法不要同时保留在旧版本上。`limit_req_zone` 需要 http 上下文，
本文件按 `conf.d/*.conf` 方式被 include，位置保持不变。

## 对外路径

| 路径 | 处理 |
| --- | --- |
| `POST /bff/v1/chat/stream` | 聊天 SSE，固定长超时/不缓冲 |
| `GET /bff/v1/sessions/{id}/events` | 会话事件 SSE，同策略：不缓冲/不缓存/长超时/不自动重试 |
| `/bff/v1/**` | 普通 BFF API（含支付回调 `/bff/v1/payments/**`） |
| `/healthz`、`/readyz`、`/meta` | 直接代理到 BFF（探针） |
| `/meta/health` | 不存在，固定 `404`（不落 SPA） |
| `/internal/**` | 固定 `404`，内部接口不出公网 |
| `/v1`、`/v1/**` | 旧前缀已下线，固定 `404`，不再代理 |

> 支付/退款回调地址必须直接登记 `https://`。80 端口统一 301，部分渠道客户端会把
> 301 后的 POST 改成 GET 而丢失 body；不要依赖 HTTP 回调地址自动跳转。

## SSE 必须项

`location = /bff/v1/chat/stream` 已经固定：

```nginx
proxy_http_version 1.1;
proxy_set_header Connection "";
proxy_buffering off;
proxy_cache off;
gzip off;
proxy_read_timeout 3600s;
proxy_send_timeout 3600s;
proxy_request_buffering off;
proxy_next_upstream off;
```

`proxy_next_upstream off` 是有意的：聊天 POST 非幂等，Nginx 自动换 BFF 重试可能产生两轮。

探针限流：`/readyz` 保持公开但加了边缘限流（`limit_req_zone ... rate=2r/s`，
`burst=5 nodelay`）。它只给探针用，不要当业务接口高频轮询；正常探针频率远低于此，
持续高频会直接收到 `503`。
精确匹配 `= /bff/v1/chat/stream` 优先于 `/bff/v1/` 前缀，聊天流不会落到普通 API 的
300s 规则。会话事件 `GET /bff/v1/sessions/{id}/events` 用独立正则 location
（`^/bff/v1/sessions/[^/]+/events$`）套同一组 SSE 策略；普通 `/bff/v1/` 的
`proxy_next_upstream` 等行为不变。旧 `/v1/chat`、`/v1/**` 已从配置移除并固定返回 404，
升级后不要再用旧路径。

## 本机验证（2026-12-11）

`bash scripts/smoke-nginx.sh`：临时自签证书 + stub BFF，验证
HTTP→HTTPS 301；`/healthz`、`/readyz`、`/meta` 的 200 与 stub 特征 body；
`/meta/health`、`/internal`、`/internal/**`、`/bff/v1` 前缀本身固定 404；
`/bff/v1/` 普通 API 与支付回调（stub 返回 204）；HTTPS 入口协商 HTTP/2；
旧 `/v1/` 404；聊天 SSE 与 `GET /bff/v1/sessions/{id}/events` 的
`text/event-stream`、`x-accel-buffering: no`，且会话事件不落到 SPA。
stub 故意分两次 flush（间隔 0.5s），Nginx 缓冲会导致两帧同时到达，脚本按到达时间断言。

另用本机 jar 启动**真实 BFF**（临时 PostgreSQL + stub Agent 上游）经同一份生产配置
跑 SSE：直连 BFF 与经 Nginx 都逐帧收到 `turn_start → turn_end`（间隔约 0.50s），
响应头 `content-type: text/event-stream`、`x-accel-buffering: no`。

**未覆盖**：真实域名/证书、公网链路、真实 Cloud/Agent 的 SSE 内容与计费；
上游 Agent 为 stub，真实模型输出仍需生产域名验收。

### 历史记录

本机 Nginx 1.31.8 已用临时自签证书验证：

```text
nginx -t                     syntax is ok / test is successful
HTTP/2 200
content-type: text/event-stream
x-accel-buffering: no
```

并实际经过 Nginx 跑通 BFF + cloud Agent + SSE provider stub：
`turn_start → content_block_delta → content_block_stop → turn_end`，
BFF 钱包从 1.00 扣到 0.999974。

2026-11-18 用旧版 `jujin.conf` 验证（临时自签证书、本机 BFF + CloudAgent，路径当时为 `/v1/chat`）：

- `nginx -t`：syntax ok / test successful；
- `http://127.0.0.1:18080/healthz` → `301`，`https://127.0.0.1:18443/healthz` → HTTP/2 `200`；
- `/internal/v1/chat` → `404`（内部接口未暴露）；
- `POST /v1/chat` → HTTP/2 `200`、`content-type: text/event-stream`、
  `x-accel-buffering: no`，完整收到 `turn_start → content_block_delta → turn_end`。

> 旧 `/v1/` 路径已下线；上面的 2026-11-18 记录仅作历史参考。

## 验证

```bash
curl -N -X POST https://api.example.com/bff/v1/chat/stream \
  -H "Authorization: Bearer <user access token>" \
  -H "Accept: text/event-stream" \
  -H "Content-Type: application/json" \
  -d '{"message":"你好"}'
```

应看到逐帧输出：

```text
event: turn_start
...
event: content_block_delta
...
event: turn_end
```

若一次性出现完整结果，检查：

- Nginx 是否 `proxy_buffering off`；
- BFF 是否使用 `SseEmitter` 逐帧 flush；
- 上游 Agent 是否每次 `emitter.send` 后 flush；
- 是否有 CDN/WAF 在缓冲。
