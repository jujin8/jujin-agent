# 基础设施全量评估（2026-11-14 快照）

> **架构状态更新（2026-11-15）**
> 本文是 2026-11-14 的评估快照，其中关于“BFF + Gateway + Agent 合并 / 全量单体”的讨论
> 已不是最终方案。最终目标为 `App → Nginx → BFF → Agent → Provider`：Gateway 不独立、
> 也不放进 BFF；provider key、LLM 调用、计价和账单归 Agent；BFF 只保留身份、钱包和支付。
>
> 当前架构：`architecture.md`
> 当前聊天契约：`bff-agent-chat-contract.md`
>
> 本文中关于 Gateway 合并、双 `Database` 绑定、三服务拓扑的段落，保留为**当时**的风险分析，
> 不再作为实施依据。

> 评估时点：2026-11-14
> 范围：`jujin-agent`、`jujin-agent-cloud`、`jujin-bff`、`jujin-gateway`
> 目的：在确定部署拓扑与整体方案前，完整盘点运行时、框架、数据、外部依赖与运维风险，避免遗漏 `freeway-cloud` 这类基础能力。

---

## 0. 结论

当前基础设施可以按十层拆解：

```text
1. 运行时与构建
2. Freeway 框架模块
3. 进程与部署拓扑
4. PostgreSQL
5. 对象/文件存储
6. LLM Gateway 与 provider
7. 搜索、抓取、行情、新闻等外部数据源
8. 支付
9. 认证、密钥、边界
10. 可观测性、测试、发布
```

没有发现完全未被识别的外部基础组件，但有以下七个必须在整体方案前拍板的问题：

1. **合并后的数据库绑定**：BFF 与 Gateway 都依赖同一个 `freeway.db` `Database`，但当前使用不同 schema；一个进程不能直接叠加两个默认 `DbModule`。
2. **多副本 SSE**：`freeway-cloud` 的注册/发现/轮询负载均衡不提供会话粘性；`SessionHub` 仍是进程内订阅。
3. **支付与 provider 密钥边界**：合并后支付私钥、LLM provider key 与 agent 工具执行在同一进程。
4. **对象存储**：cloud 当前把文件以 Base64 存进 PostgreSQL，不是可长期扩展的对象存储。
5. **服务发现控制面**：freeway FleetRegistry 需要自建注册节点；核心没有 K8s endpoints 适配器，不能与 K8s Service 同时无脑启用。
6. **跨副本限流/配额**：当前没有 Redis，`freeway-cloud` 的 rate limiter 是进程内的。
7. **可观测性出口**：只有自定义 metrics 与文件日志，没有 Prometheus/OTel 导出、告警和集中日志。

---

## 1. 评估边界

本次评估覆盖：

- 四个服务的 POM、模块装配、配置键与环境变量；
- `freeway-core` 的模块与 `freeway-cloud` 能力边界；
- PostgreSQL schema、连接池、迁移、租约与分区；
- 对象存储、LLM 出口、支付 SDK、外部数据源；
- 多副本、SSE、认证、密钥、观测、测试与发布。

本次没有完成、也不能假装完成的部分：

- 真实微信/支付宝商户的 0.01 元全链路验证（缺商户凭据）；
- 生产 K8s 集群的 Ingress/LB/存储类实测（仓库里还没有生产清单）；
- 多副本 SSE 压测与故障演练；
- `freeway 2.0.0-SNAPSHOT` 上游后续变更的兼容性验证。

---

## 2. 运行时与构建

| 项 | 当前 | 风险 |
|---|---|---|
| JDK | 25（HotSpot） | 生产镜像必须固定 25；不要用 OpenJ9 跑指标预计算 |
| Maven | 3.10.0 | 构建环境固定；CI 需同版本 |
| 前端 | Node + npm + Vite/Rolldown | 产物嵌入后端；Node 版本未锁死 |
| Freeway | `2.0.0-SNAPSHOT` | 快照非不可变发布版；需固定缓存或镜像 |
| 打包 | shaded jar | 合并 BFF 后支付 SDK、PDF、SQLite 等依赖进入同一镜像 |
| 架构守卫 | `mvn verify` 六道 | 合并模块后需同步依赖/路由/端口守卫 |
| 测试库 | 真实 PostgreSQL | 不使用 H2；CI 需要 PG service |

**风险点：**

- Freeway snapshot 可能在无感知情况下变化，构建不可完全复现；
- 三个仓库分别声明 Freeway 版本，升级时容易漂移；
- 合并后 jar 变大，CVE 影响面扩大；
- BFF 的微信/支付宝 SDK 与 agent 依赖可能出现传递依赖冲突。

---

## 3. Freeway 模块依赖

### 3.1 当前使用

所有服务共用：

```text
freeway-ioc
freeway-commons
freeway-http
freeway-db
freeway-flow
freeway-boot
```

`jujin-agent-cloud` 额外使用：

```text
freeway-cloud
```

`freeway-cloud` 的 `CloudModule` bundle 包含八个子模块：

```text
CloudContextModule     上下文传播
SecretModule           密钥文件/符号解析
DiscoveryModule        服务注册与发现
RpcModule              远程调用
ObserveModule          metrics/tracer
ResilienceModule       RPC 重试/熔断/限流
HealthModule           live/ready
StorageModule          本地文件对象存储
```

不在 bundle 内、需要显式放置：

```text
EventMeshModule        跨节点事件网格
RegistryServerModule   注册节点服务端
FleetRegistryModule    注册节点舰队客户端
```

### 3.2 接入矩阵

| 服务 | freeway-cloud | 注册/发现 | 说明 |
|---|---|---|---|
| `jujin-agent` local | 否 | 无 | 单机运行 |
| `jujin-agent-cloud` | 是，条件加载 | 配置 `JJ_CLOUD_REGISTRY_NODES` 时启用 Fleet | 未配置时保持单实例/进程内行为 |
| `jujin-bff` | 否 | 无 | 独立进程 |
| `jujin-gateway` | 否 | 无 | 独立进程 |

### 3.3 freeway-cloud 能力边界

| 能力 | 能解决 | 不能解决 |
|---|---|---|
| `ServiceRegistry` / `ServiceDiscovery` | 多副本实例注册、发现、心跳、停机摘除 | SSE 会话粘性、业务状态共享 |
| `LoadBalancerDefault` | 加权轮询 | 同一会话固定到同一副本 |
| `HealthModule` | readiness/live、启动门、drain | 业务健康定义 |
| `ResilienceModule` | RPC 重试、熔断、限流 | 直接 `HttpClient` 调 LLM 不会自动生效 |
| `StorageModule` | 本地文件对象存储 | 多副本共享 S3/OSS |
| `SecretModule` | 密钥文件与符号解析 | K8s Secret/Vault 自动集成 |
| `EventMeshModule` | 跨节点通知、发现驱动 mesh | 持久化事件、at-least-once 投递 |
| `RpcModule` | unary RPC | SSE/长流不能走 RPC |

**关键风险：**

- `FleetRegistryModule` 必须配置 `freeway.cloud.registry.nodes`，模块放置但键为空会启动失败；
- 注册节点自身无持久化、无共识复制，HA 依赖客户端扇出；
- 核心没有 K8s endpoints 适配器；Consul 适配器在 ext，不在当前依赖；
- `CloudModule` 会同时引入 RPC、health、metrics、storage 绑定，不是“只加注册发现”；
- `EventMeshModule` 是 at-most-once，不能作为账单、会话事件或审计事实来源；
- `CloudContextModule` 使用 ScopedValue，线程池不会自动继承，异步任务需要显式传播；
- `SecretModule` 的密钥文件路径/白名单仅 `-D` 系统属性生效，写入配置文件或环境变量无效。

---

## 4. 进程与部署拓扑

### 4.1 当前端口

```text
jujin-agent        :8080  local
jujin-agent-cloud  :8082  cloud
jujin-bff          :8081
jujin-gateway      :8083
```

### 4.2 候选拓扑

**A. 三服务独立部署（当前）**

```text
App → BFF → Agent → Gateway → Provider
```

问题：

- 多层网络跳转；
- 内部 JWT、agent token、gateway token 三套鉴权；
- BFF/Gateway/Agent 分别扩缩容与发布；
- 跨进程 SSE 与会话状态复杂。

**B. Modular monolith（建议评估）**

```text
一个 jujin-agent-cloud 进程
├─ BffModule
├─ LlmGatewayModule
├─ AgentCloudModule
└─ freeway-cloud（可选）
```

边界靠模块、schema、接口，而不是网络。  
优点是一个镜像、一套配置、无内部代理；代价是扩缩容/故障域/密钥边界合并。

**C. 单体但保留可选拆分**

默认单进程，Gateway 或 BFF 保留独立启动入口，等安全或容量压力出现再拆。

### 4.3 部署层依赖

如果上 K8s，需要：

```text
Deployment / ReplicaSet
Service
Ingress / Gateway API
ConfigMap / Secret
HPA
PodDisruptionBudget
readinessProbe / livenessProbe / startupProbe
terminationGracePeriodSeconds + preStop
拓扑分布 / 反亲和
资源 requests/limits
迁移 Job 或启动迁移
```

**风险：**

- 没有生产清单，以上都还没实测；
- SSE 长连接与 Ingress idle timeout、proxy buffering、body size 需要专门配置；
- rolling update 时旧副本 drain 必须覆盖 SSE/LLM 长任务；
- HPA 依据 CPU 对 LLM/SSE 不准，可能需要并发/队列深度指标；
- 单进程合并后，BFF/Gateway/Agent 无法独立扩缩容。

---

## 5. PostgreSQL

### 5.1 当前使用

| 使用方 | 配置键 | schema |
|---|---|---|
| BFF | `BFF_DB_URL` → `freeway.db.url` | `bff` |
| Gateway | `GATEWAY_DB_URL` → `freeway.db.url` | `gateway` |
| Agent cloud | `JJ_CLOUD_POSTGRES_URL` → `agent.cloud.postgres.url` | `cloud` |
| Agent local | SQLite/本地文件 | — |

### 5.2 主要表

BFF：

```text
bff_user
bff_account
bff_refresh_token
bff_wallet
bff_model_price
bff_billing_reservation
bff_billing_usage
bff_payment_order
bff_payment_callback
bff_refund
```

Gateway：

```text
usage_event
```

Agent cloud：

```text
cloud_session
cloud_session_event（月分区）
cloud_session_event_archive
cloud_watchlist
cloud_portfolio
cloud_memory
cloud_user_profile
cloud_account
cloud_schedule
cloud_schedule_run
cloud_diagnosis
cloud_diagnosis_memory
cloud_node_detail
cloud_turn_lease
cloud_turn_queue
cloud_steer_mailbox
cloud_approval_grant
cloud_async_running
cloud_async_slot
cloud_object
```

### 5.3 关键风险

#### R1：合并后 `Database` 绑定冲突（P0）

BFF 与 Gateway 都直接注入：

```java
com.jujin.freeway.db.Database
```

并分别通过：

```text
freeway.db.url
```

指向不同 schema。

一个进程的默认组合根只有一个 `DbModule`/默认 `Database`，直接叠加会冲突。可选路径：

1. BFF/Gateway 表放同一 schema；
2. 自建多数据源/命名 `Database` 绑定，改所有 repository；
3. BFF/Gateway 保留独立进程；
4. 通过表名前缀与统一迁移合并。

这必须在合并方案里明确，不能留到实现时临时处理。

#### R2：连接池总量（P1）

单副本可能同时存在：

```text
BFF pool
Gateway pool
CloudDatabase pool
```

合并后如果保留多个 pool，副本数 × pool 可能超过 PostgreSQL `max_connections`。

需要：

- 统一连接预算；
- 或合并为一个共享 pool；
- 或引入 PgBouncer；
- 或限制 HPA 副本数。

#### R3：迁移（P1）

当前迁移：

```text
BFF V1–V4
Gateway V1
Cloud V1–V16
```

需要明确：

- 启动迁移还是独立 Job；
- 多副本同时启动时的迁移锁；
- 失败回滚/向前兼容；
- 三套 schema 的部署顺序。

#### R4：分区与归档（P1）

`cloud_session_event` 按月分区，存在 archive 表与 archiver lease。

需要验证：

- 新月份分区是否在写入前创建；
- 归档后历史查询是否仍完整；
- 多副本 archiver 是否只跑一个；
- 分区 detach/drop 的保留策略。

#### R5：数据增长（P1）

- session event 是主要增长源；
- `cloud_object` 存 Base64，约 33% 膨胀；
- 支付/usage 审计数据长期保留；
- 备份/PITR 策略尚未定义。

#### R6：没有 Redis（P1）

设计文档曾提 Redis 用于配额/限流/锁，但实际没有部署。  
合并后需要决定：

- 继续用 PostgreSQL 原子更新；
- 引入 Redis；
- 或接受 freeway-cloud 进程内 limiter（不跨副本）。

---

## 6. 对象/文件存储

### 6.1 现状

```text
local：FileObjectStorage
cloud：PostgresObjectStorage → cloud_object 表存 Base64
```

用途：

- 报告 Markdown/HTML；
- 文档/网页物化；
- 投喂箱；
- 未来 App 附件/PDF。

### 6.2 风险

- Base64 膨胀，备份/WAL/TOAST 压力；
- 大文件不适合进 PG；
- 多副本可读，但不是 S3/OSS 语义；
- `freeway-cloud` `StorageModule` 默认是本地文件系统，多副本不共享；
- App `/v1/files` 需要：
  - 文件大小/类型限制；
  - 账户隔离；
  - 签名 URL；
  - 生命周期与清理；
  - 恶意文档/病毒检查；
  - 下载审计。

### 6.3 待选

```text
继续 PG blob
S3 兼容（AWS S3 / MinIO / 云 OSS）
独立文件服务
```

---

## 7. LLM Gateway 与 provider

### 7.1 现状

```text
Agent → LLM_BASE_URL → Gateway :8083 → provider
BFF 负责模型价格、预扣、结算、usage
```

关键配置：

```text
LLM_BASE_URL
LLM_API_KEY
LLM_FAST_MODEL
LLM_DEEP_MODEL
LLM_BACKUP_URL
LLM_MAX_CONCURRENCY
GATEWAY_PROVIDER_API_KEY
BFF_GATEWAY_MODELS
BFF_MODEL_PRICE
```

### 7.2 风险

- provider key 安全；
- Gateway 与 agent 合并后，key 在 agent 进程；
- 模型价格未配置时 fail closed（`PRICE_NOT_CONFIGURED`）；
- `LLM_BACKUP_URL` 仍为空，retry exhausted 只做过 stub 验证；
- 单进程并发上限 × 副本数 → provider 429；
- 流式 150s 超时与 Ingress/LB 超时；
- usage/cache token 与 billing 结算一致性；
- `/v1/models` 的 provider 兼容性；
- 真实 provider 续写冒烟只覆盖测试配置，不是生产 SLA。

---

## 8. 外部数据源

| 来源 | 用途 | 风险 |
|---|---|---|
| 腾讯行情 | CN K 线/报价 | 限流、字段变更 |
| 东方财富 | 行情/板块/公告 | `push2 clist` 已被浏览器上下文风控；板块靠 derived 兜底 |
| 雅虎/财经 RSS | US/HK/新闻 | 可用性、延迟 |
| Infoway | 增强数据 | API key；未配置时优雅降级 |
| DeepSeek/Tavily/Brave | `web_search` | key、费用、429、结果质量 |
| DeepSeek fetch | `web_fetch` | key；未配置回退本地抓取 |
| 巨潮/公告 | 新闻/公告 | 解析质量、更新频率 |
| 本地 Bing 兜底 | 无搜索 API | 正文噪声，不适合当结构化结果 |

风险：

- 免费源随时可能变更/风控；
- 多副本同时 warmup/采集会放大请求；
- 数据新鲜度、停牌、节假日；
- 新闻/资金流覆盖率低；
- 外部 API key 分散在 config/env；
- SSRF/内容质量已有基础守卫，但需要持续验证；
- 数据源许可/商用条款未系统评估。

---

## 9. 支付

### 9.1 现状

```text
微信支付 SDK
支付宝 SDK
订单/回调/退款/对账
BFF wallet / credit_limit / unpaid_amount
```

依赖配置：

```text
BFF_WECHAT_MCH_ID
BFF_WECHAT_APP_ID
BFF_WECHAT_SERIAL_NO
BFF_WECHAT_PRIVATE_KEY_PATH
BFF_WECHAT_API_V3_KEY
BFF_WECHAT_NOTIFY_URL
BFF_WECHAT_REFUND_NOTIFY_URL
BFF_ALIPAY_APP_ID
BFF_ALIPAY_PRIVATE_KEY
BFF_ALIPAY_PUBLIC_KEY
BFF_ALIPAY_GATEWAY
BFF_ALIPAY_NOTIFY_URL
```

### 9.2 风险

- 没有真实商户凭据，0.01 元全链路未验证；
- 支付私钥是最高敏感凭据；
- 回调公网 URL/TLS/签名/重放/幂等；
- 退款回调、部分退款、对账；
- 合并后支付私钥与 agent 工具执行同进程；
- 支付回调绕过用户 JWT，需要独立鉴权；
- 金额/币种/订单状态机；
- 微信/支付宝 SDK 的依赖与 CVE 需要持续跟踪。

---

## 10. 认证、密钥与边界

### 10.1 当前身份

```text
BFF 用户 JWT
BFF refresh token
agent JWT（aud=jujin-agent）
gateway JWT（aud=jujin-gateway）
BFF internal key
provider key
payment keys
DB password
webhook secret
```

### 10.2 风险

- 合并后认证链必须统一，不能两套 filter 同时拦截；
- JWT issuer/audience/secret 轮换；
- refresh token 存储/撤销；
- 登录暴力破解/限流；
- CORS/CSRF；
- 公网回调路由；
- 账户选择只能来自已验证身份；
- `SecretStore` 当前不是必选，K8s Secret/Vault 尚未接入；
- 支付/provider key 是否允许同进程必须由产品确认；
- 日志中密钥/令牌脱敏需要专项检查。

---

## 11. 多副本与会话状态

### 11.1 已 Postgres 化

```text
TurnLease
TurnQueue
SteerMailbox
ApprovalGrant
AsyncRunning / AsyncSlot
SessionStore / events / partitions
Schedule lease
Archive lease
```

### 11.2 仍在本地的

```text
SessionHub 订阅者
AsyncTurns 线程池
MetricsCollector
各类内存缓存
GatewayTokenRegistry
```

### 11.3 风险

- SSE 订阅和 turn 执行可能在不同副本；
- 需要 sticky session 或共享事件总线；
- `freeway-cloud` 的 `LoadBalancerDefault` 是轮询，不保证 sticky；
- K8s Service 也不保证；
- `EventMeshModule` 是 at-most-once，不能作为会话事件事实；
- 定时任务 lease 可防重复，但长任务/重启恢复要验证；
- 每副本 warmup/采集重复请求外部源；
- agent 取消/中断是进程内信号，跨副本需要 DB/总线传递。

**结论：多副本 SSE 是合并架构的第二个硬风险，不能靠“加 freeway-cloud”解决。**

---

## 12. 可观测性与运维

### 12.1 当前

```text
SLF4J/日志文件
/api/metrics 自定义
/api/metrics/llm
/api/metrics/debate
/api/metrics/channels
freeway-cloud 可提供 /metrics、/health/live、/health/ready
```

### 12.2 缺口

- 没有 Prometheus 抓取/长期存储；
- 没有 Grafana/告警；
- 没有 OpenTelemetry exporter；
- 日志没有集中采集/结构化字段规范；
- 没有请求级 trace 串起 BFF/agent/gateway；
- 没有 LLM/支付/数据库 SLO；
- 没有容量规划（连接池、副本数、429）；
- 自定义 metrics 与 freeway metrics 的语义需要统一。

---

## 13. 测试与发布

### 13.1 当前

```text
1965 tests / 0 failures / 3 skipped
真实 PostgreSQL 测试
真实 provider / gateway 续写 live 测试默认 skip
```

### 13.2 缺口

- 没有负载测试/SSE 并发测试；
- 没有多副本压测；
- 没有 registry 节点故障/DB 故障/支付回调重放演练；
- 没有 staging；
- 没有支付真实商户验证；
- Freeway snapshot 非不可变；
- 三仓库/多服务发布顺序未定义；
- 合并后需要新增模块边界/路由/数据库守卫。

---

## 14. 风险清单

### P0：合并前必须解决

1. BFF/Gateway 的 `Database` 绑定冲突；
2. 多副本 SSE / 会话粘性；
3. 支付/provider 密钥同进程的安全边界；
4. 对象存储选择；
5. 真实支付凭据与验收路径。

### P1：上线前必须解决

6. 统一认证过滤器/身份模型；
7. 连接池预算与 PG 连接数；
8. 迁移顺序/锁/备份/PITR；
9. 观测导出与告警；
10. Registry vs K8s Service 的控制面选择；
11. 限流/配额是否跨副本（Redis 或 PG）；
12. 外部数据源限流与多副本采集；
13. 日志脱敏与密钥管理；
14. 负载/故障/恢复测试；
15. SSE 超时、重连、事件保留。

### P2：可后置

16. 多 provider/模型路由；
17. 多区域/多集群；
18. 细粒度成本核算；
19. 文件病毒扫描/CDN；
20. 独立 Gateway 的外部 API 产品化。

---

## 15. 当时的待拍板项（历史，已被 architecture.md 取代）

1. **部署形态**
   - 单体 modular monolith；
   - 还是 BFF/agent/gateway 分离；
   - 还是默认单体、保留可选拆分。

2. **服务发现**
   - freeway FleetRegistry + 自建注册节点；
   - 还是 K8s Service/Ingress；
   - 还是两者并存（需要明确谁负责路由、谁负责健康）。

3. **数据库**
   - BFF/Gateway 同 schema；
   - 还是多 `Database` 绑定；
   - 连接池是否统一/PgBouncer。

4. **对象存储**
   - 继续 PostgreSQL blob；
   - 还是 S3/MinIO/OSS。

5. **密钥边界**
   - 支付私钥、provider key 是否允许与 agent 同进程；
   - 是否引入 Vault/K8s Secret + SecretStore。

6. **多副本会话**
   - sticky session；
   - 还是共享事件总线/DB 轮询。

7. **是否保留独立 Gateway/BFF**
   - 默认单体；
   - 还是保留拆分能力作为可选部署。

---

## 16. 核对结论

按上述十层重新核对现有代码、POM、配置、Freeway 文档与运行方式后，没有发现其他完全未列出的外部基础设施组件。

上述七项不是实现细节，而是会改变模块边界、数据库归属、安全边界和部署方式的架构决策。确认后再出整体方案，方案顺序为：

```text
部署拓扑
→ 模块边界
→ 认证/密钥
→ 数据库/对象存储
→ 多副本与 SSE
→ 观测/发布
→ API 协议
→ 迁移步骤
```
