# jujin-agent 架构合并与 App Chat API 交接文档

> **历史快照（2026-11-14）**：本文记录的是当时的评估草案。后续已调整为
> `App → Nginx → BFF → Agent → Provider`：Gateway 不独立、也不放进 BFF；
> provider key 与计价/账单在 Agent，BFF 只保留身份、钱包与支付。
> 最新接口契约以 `docs/bff-agent-chat-contract.md` 为准。

> 生成时点：2026-11-14
> 用途：新对话交接；不包含开场白，可直接作为任务背景阅读。

---

## 一句话背景

`jujin-agent` 是 AI 量化平台，当前还有独立的 `jujin-bff`（用户/账户/计费/支付）和 `jujin-gateway`（LLM Token Gateway）。本轮讨论了把三者合并为 **modular monolith**，并设计了面向 App 的 Jujin Chat API。

**目前只完成了 infra 评估和文档，没有开始合并代码，也没有实现 `/v1/chat`。**

---

## 当前仓库状态

三个仓库都在 `main`，已推送，工作区干净：

```text
jujin-agent   37bca402 docs: 增加基础设施全量评估
              cfd77498 feat: agent-cloud 接入 freeway 注册发现
jujin-bff     9967387
jujin-gateway a5a148d
```

测试基线：

```text
jujin-agent: 1965 passed / 0 failed / 3 skipped
jujin-bff: 6
jujin-gateway: 4
```

当前服务：

```text
jujin-agent local   :8080
jujin-agent-cloud   :8082
jujin-bff           :8081
jujin-gateway       :8083
```

`jujin-agent-cloud` 已接入 `freeway-cloud`，但仅配置 `JJ_CLOUD_REGISTRY_NODES` 时启用 Fleet 注册；BFF/Gateway 目前**没有**接 `freeway-cloud`。

---

## 本轮核心结论

### 1. 架构方向：优先 modular monolith

讨论结论是：

```text
一个 jujin-agent-cloud 进程
├─ BffModule
├─ LlmGatewayModule
├─ AgentCloudModule
└─ freeway-cloud（可选）
```

目标：

- 一个 jar / 一个 Deployment；
- 去掉 BFF→Agent 内部代理；
- 去掉 `aud=jujin-agent` 内部 JWT；
- 去掉 Agent→Gateway 跨进程 token 换取；
- 保留模块边界，不靠网络分层。

但**尚未最终拍板**，因为还有 7 个 infra 决策（见下）。

用户明确反对“为了分层而分层”；`freeway-cloud` 的定位是**多副本云原生运行**，不是用来证明应该拆成多个服务。

---

### 2. App API：做 Jujin 自己的 `/v1/chat`，不照搬 provider 协议

参考 `/Users/dzb/Projects/chat-demo` 的 Anthropic 风格 API：

```text
POST /anthropic/v1/messages
content blocks: text / thinking / server_tool_use / web_search_result / ...
citations
stop_reason
usage
Files API
/models
```

结论：

> **吸收它的“内容块 + 生命周期 + citations + stop/usage”能力，但协议必须是 Jujin 产品协议。**

建议：

```http
POST /v1/chat
Authorization: Bearer <user access token>
Accept: text/event-stream
```

```json
{
  "sessionId": "s_abc",
  "message": "分析 600519",
  "attachments": ["file_123"],
  "thinking": true,
  "model": "default"
}
```

SSE 事件：

```text
message_start
content_block_start
content_block_delta
content_block_stop
tool_started
tool_finished
citation
message_delta
message_stop
```

其他接口：

```text
GET  /v1/chat/sessions
GET  /v1/chat/sessions/{id}/messages
POST /v1/chat/sessions/{id}/interrupt
POST /v1/chat/sessions/{id}/continue
POST /v1/chat/sessions/{id}/approvals
POST /v1/files
GET  /v1/files/{id}
DELETE /v1/files/{id}
```

**绝不暴露：**

```text
provider API key
provider model 名
/anthropic/v1/messages
latest_reminder role
provider file_id
内部 tool registry / server tool 细节
```

当前 `/api/chat` 只有最终文本，`/api/sessions/{id}/events` 是内部执行事件，不适合作为 App 公共协议。建议保留内部事件作为执行/回放事实，新增 `/v1/chat` 作为 App 公共 API。

---

### 3. Infra 评估：已整理成文档

新增并提交：

```text
docs/infra-assessment.md
```

提交：

```text
37bca402 docs: 增加基础设施全量评估
```

文档按十层覆盖：

```text
运行时/构建
Freeway 模块
进程/部署拓扑
PostgreSQL
对象/文件存储
LLM Gateway/provider
外部数据源
支付
认证/密钥
可观测性/测试/发布
```

---

## 七个必须在整体方案前拍板的 Infra 决策

### 1. 部署形态

- modular monolith；
- 三服务分离；
- 默认单体、保留可选拆分。

### 2. 服务发现

- freeway FleetRegistry + 自建注册节点；
- K8s Service/Ingress；
- 两者并存。

注意：`freeway-cloud` 核心没有 K8s endpoints 适配器；FleetRegistry 需要注册节点。不要把 Fleet 和 K8s Service 无脑同时启用。

### 3. 数据库绑定（P0）

BFF 和 Gateway 都注入：

```java
com.jujin.freeway.db.Database
```

都通过：

```text
freeway.db.url
```

但当前 schema 不同：

```text
bff
gateway
```

一个进程默认只有一个 `DbModule`/默认 `Database`，不能直接叠加。必须先选：

1. BFF/Gateway 表放同一 schema；
2. 自建多数据源/命名 `Database`，改 repository；
3. BFF/Gateway 保留独立进程；
4. 统一表名前缀 + 迁移合并。

这是合并前**头号阻塞项**。

### 4. 对象存储

当前：

```text
local：FileObjectStorage
cloud：PostgresObjectStorage → cloud_object 表存 Base64
```

风险：

- Base64 膨胀；
- 大文件进 PG，备份/WAL 压力；
- 不是 S3/OSS 语义；
- App 附件需要账户隔离、签名 URL、生命周期、病毒检查。

待选：

```text
继续 PG blob
S3/MinIO/云 OSS
独立文件服务
```

### 5. 支付/provider 密钥边界

合并后：

- 微信/支付宝私钥；
- LLM provider key；
- agent 工具执行；

在同一进程。

这是安全边界变化。需要明确：

- 是否接受；
- 是否用 Vault/K8s Secret；
- 是否保留 Gateway/BFF 可选拆分。

### 6. 多副本 SSE

已 Postgres 化：

```text
TurnLease / TurnQueue / SteerMailbox / ApprovalGrant
AsyncRunning / AsyncSlot
SessionStore / events / partitions
Schedule lease / Archive lease
```

仍在本地：

```text
SessionHub 订阅者
AsyncTurns 线程池
MetricsCollector
内存缓存
GatewayTokenRegistry
```

风险：

- SSE 订阅和 turn 执行可能不在同一副本；
- `freeway-cloud` 的负载均衡是轮询，不保证 sticky；
- K8s Service 也不保证；
- `EventMeshModule` 是 at-most-once，不能作为会话事件事实。

需要选：

```text
sticky session
或共享事件总线/DB 轮询
```

### 7. 跨副本限流/配额

当前没有 Redis。
`freeway-cloud` 的 rate limiter 是进程内的，不跨副本。

需要选：

```text
PostgreSQL 原子更新
Redis
接受进程内限流
```

---

## 其他重要 Infra 风险

### PostgreSQL

- 连接池：BFF/Gateway/Cloud 三套 pool 合并后可能超过 `max_connections`；
- 迁移：BFF V1–V4、Gateway V1、Cloud V1–V16，需要迁移顺序/锁/回滚；
- `cloud_session_event` 月分区 + archive，需要验证新分区创建、归档查询、单副本 archiver；
- 备份/PITR 未定义。

### Freeway

- `2.0.0-SNAPSHOT` 非不可变版本；
- `CloudModule` 会同时引入 RPC/health/metrics/storage；
- `ResilienceModule` 只作用于 RPC，不会自动包住直接 `HttpClient` 的 LLM 调用；
- `CloudContextModule` 使用 ScopedValue，线程池不自动继承；
- `SecretModule` 密钥文件路径/白名单仅 `-D` 生效；
- 模块名冲突已解决：jujin 自己的云装配叫 `AgentCloudModule`，freeway 的叫 `com.jujin.freeway.cloud.CloudModule`；
- Freeway 重复声明同一个模块类会启动失败；
- 测试里需要 `.autoDiscovery(false)` 避免 `DbModule` 自动绑定。

### LLM

- provider key 安全；
- 模型价格未配置 fail closed；
- `LLM_BACKUP_URL` 仍为空，retry exhausted 只做过 stub 验证；
- 并发上限 × 副本数 → provider 429；
- 流式 150s 与 Ingress/LB 超时；
- usage/cache 与 billing 结算一致性。

### 支付

- 没有真实商户凭据，0.01 元全链路未验证；
- 回调公网 URL/TLS/签名/重放/幂等；
- 退款/部分退款/对账；
- 支付私钥与 agent 同进程的风险。

### 观测

当前只有：

```text
SLF4J/日志文件
/api/metrics 自定义
freeway /metrics、/health/live、/health/ready
```

缺口：

- 没有 Prometheus/Grafana/告警；
- 没有 OpenTelemetry exporter；
- 没有集中日志；
- 没有请求级 trace；
- 没有 LLM/支付/DB SLO。

### 外部数据源

- 东方财富 `push2 clist` 有浏览器上下文风控；
- 板块靠 derived 兜底；
- 新闻/资金流覆盖率低；
- 多副本 warmup/采集会放大外部请求；
- 搜索/抓取/Infoway 的 key 分散；
- 免费源随时可能变更。

---

## 建议的下一步顺序

1. **先拍板 7 个 infra 决策**，尤其是：
   - 数据库绑定；
   - 多副本 SSE；
   - 密钥边界；
   - 服务发现控制面。
2. 设计统一组合根：
   - `AgentCloudModule + BffModule + LlmGatewayModule + freeway-cloud`；
   - 统一 `BffUserContext` → `RequestAccount`；
   - 一张 HttpModule 路由表，按 public/user-JWT/internal 分类鉴权。
3. 合并数据库配置：
   - 确定 schema；
   - 统一连接池；
   - 迁移顺序。
4. 实现 `/v1/chat`：
   - SSE 内容块生命周期；
   - citations；
   - tool started/finished；
   - stopReason/usage；
   - interrupt/continue；
   - attachments/files。
5. 多副本：
   - 单服务注册；
   - K8s Service LB；
   - sticky 或共享事件；
   - SSE 重连与事件保留。
6. 补测试：
   - 模块边界；
   - 路由鉴权；
   - `/v1/chat` 协议；
   - 多副本 SSE；
   - 真实 PG；
   - 支付真实凭据（如果可用）。

---

## 关键约束

- **不要重复做 infra 评估**，先读 `docs/infra-assessment.md`。
- 不使用 H2；cloud/DB 测试用真实 PostgreSQL。
- 不伪造数据；“空结果 ≠ 失败”。
- 质量只统计 OK/PARTIAL；confidence=0 视为 unknown。
- 失败不得伪造成 `AgentReply`。
- 不虚构模型价格；BFF 必须配置 `bff_model_price`，Gateway fail closed。
- 债务必须显式 `unpaidAmount`，不得伪装成已结清。
- 提交前跑：

```bash
export JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home
mvn -o -DskipFrontend=true verify
```

- 首次 snapshot 变更不要加 `-o`；缓存后再用 `-o`。
- 同步更新 `AGENTS.md`、`docs/refactor-state.md`、`CHANGELOG.md`。
- 用真实重启 + live HTTP 验证，不要只跑单测。
- 用户要求步骤式推进，每完成一步汇报进度。
- 面向用户的错误报告用简体中文。
- 不要为了“分层”而拆服务；`freeway-cloud` 只用于多副本运行，不是拆分理由。
