# Nginx 入口配置

这是 **Nginx 配置的唯一真源**，`AGENTS.md` / `docs/deployment.md` 不再复制配置正文。

固定拓扑：

```text
浏览器 / App
 │ HTTPS
 ▼
Nginx（只暴露 BFF）
 │ /v1/* → BFF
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

## SSE 必须项

`location = /v1/chat` 已经固定：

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

## 本机验证记录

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

2026-11-18 用当前 `jujin.conf` 重新验证（临时自签证书、本机 BFF + CloudAgent）：

- `nginx -t`：syntax ok / test successful；
- `http://127.0.0.1:18080/healthz` → `301`，`https://127.0.0.1:18443/healthz` → HTTP/2 `200`；
- `/internal/v1/chat` → `404`（内部接口未暴露）；
- `POST /v1/chat` → HTTP/2 `200`、`content-type: text/event-stream`、
  `x-accel-buffering: no`，完整收到 `turn_start → content_block_delta → turn_end`。

## 验证

```bash
curl -N -X POST https://api.example.com/v1/chat \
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
