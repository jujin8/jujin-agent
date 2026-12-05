# jujin-agent 四工程项目边界重构方案

## 1. 目标

将当前平铺的 Maven 模块重组为四个有明确职责的项目：

```text
jujin-agent/
├─ jujin-engine
├─ jujin-local
├─ jujin-cloud
├─ jujin-bff
├─ contracts/
├─ scripts/
└─ docs/
```

核心目标：

1. `jujin-engine` 是唯一业务执行核心；
2. local/cloud 只提供部署、存储、传输和执行适配器；
3. local/cloud 不复制业务语义；
4. BFF 只做外部多账号 API/鉴权/SSE 适配，不承载 Agent/量化业务；
5. 四个项目可独立构建、测试、发布；
6. 项目边界由自动守卫钉住，而不是只靠目录约定。

## 2. 非目标

本轮不追求：

- 一次性重命名所有 Java package；
- engine 完全移除 Freeway；
- 一次性删除所有旧模块；
- 同时重写 UI/BFF；
- 在没有真实环境前继续扩展 S3 等超前能力。

优先做依赖倒置和工程边界，package 命名可以后移。

### 2.1 “无依赖”的精确定义

本方案里的“engine 独立”只指：

```text
jujin-engine 不依赖 jujin-agent 体系内的 local/cloud/bff
```

不是：

```text
jujin-engine 不能有任何 Maven 依赖
```

engine 可以继续使用 JDK、Freeway、日志、HTTP client、序列化等第三方库；
它是否包含 DB/HTTP 实现，属于 engine 内部模块职责问题，不是工程间依赖问题。
后续如果要把 engine-core 做得更纯，是独立的设计优化，不是四项目拆分的前提。

### 2.2 engine 是 library，不是 application

`jujin-engine` 发布的是库：

```text
engine-*.jar
jujin-engine-bom
```

它不发布：

- `main()` 入口；
- `jujin` 启动命令；
- Cloud API/Worker 进程；
- Docker image；
- 本地 TUI/WebUI；
- 调度器/HTTP server/数据库连接池的进程级启动器。

Engine 可以包含执行循环、图编排和 use case，但这些必须由宿主显式构造和启动：

```java
var engine = Engine.builder()
    .ports(...)
    .build();

engine.chat(...);
engine.diagnose(...);
engine.backtest(...);
```

宿主负责：

| 职责 | local | cloud |
|---|---|---|
| 进程入口 | `jujin` / `jujin web` | `CloudApp` / `CloudRunnerApp` |
| 配置 | `JJ_HOME` / `JJ_DATA` | PG/object/JWT/worker |
| 数据库连接池 | SQLite | PostgreSQL |
| 调度与后台线程 | local scheduler | scheduler + worker lease |
| HTTP/TUI | local-web/TUI | cloud-api |
| migration | local-sqlite | cloud-migrations |
| 生命周期关闭 | local-app | cloud-api/cloud-runner |

因此 engine 的边界不是“不能有第三方依赖”，而是：

```text
jujin-engine 不拥有独立的可运行生命周期
```

Local/Cloud 是两个不同的 library host；同一个 engine jar 不应包含
`CloudApp`、`LocalApp`、`jujin` 命令或任何环境选择逻辑。

## 3. 目标目录

### 3.1 jujin-engine

```text
jujin-engine/
├─ engine-model
├─ engine-ports
├─ engine-core
├─ engine-market
├─ engine-quant
├─ engine-content
├─ engine-account-ledger
├─ engine-analysis
├─ engine-abilities
├─ engine-connectors
├─ engine-api
└─ engine-testkit
```

职责：

| 模块 | 职责 |
|---|---|
| engine-model | 纯 record/enum/事件模型，无 IO |
| engine-ports | 存储/市场/LLM/Job/对象存储等端口 |
| engine-core | agent loop、session、effects、harness、run/job 语义 |
| engine-market | 行情、指标、市场领域、采集编排 |
| engine-quant | 因子、回测、评分、策略 |
| engine-content | 文档、报告、搜索/抓取领域与端口 |
| engine-account-ledger | 账户上下文、账本、归因领域 |
| engine-analysis | assess、judgment、诊断图、分析员编排 |
| engine-abilities | 面向 Agent 的 tool/use case 能力 |
| engine-connectors | 共享外部数据源客户端（仅 HTTP/client，不碰 DB/UI） |
| engine-api | 对外 facade、use case 接口、启动入口契约 |
| engine-testkit | fake ports、fixture、port contract tests |

建议的 `engine-core` 模块依赖白名单（这是模块职责收敛，不是“engine 全局无依赖”）：

```text
JDK
freeway-commons（可评估）
slf4j
engine-model
engine-ports
```

禁止：

```text
freeway-db
freeway-http
freeway-boot
SQLite/PG JDBC
S3/OSS SDK
jujin-local / jujin-cloud / jujin-bff
```

`engine-connectors` 是 engine 内部允许包含共享 HTTP client 的模块。
它与 engine-core 隔离，是为了避免把外部数据源细节扩散到核心执行逻辑；
不是要求 engine 项目不能依赖 HTTP 客户端库。

### 3.2 jujin-local

```text
jujin-local/
├─ local-app
├─ local-tui
├─ local-web
├─ local-sqlite
├─ local-files
├─ local-wiring
└─ webui
```

职责：

- `local-app`：composition root，组装 engine + SQLite + 文件 + TUI/Web；
- `local-tui`：`jujin` 命令、TUI；
- `local-web`：本地 HTTP API、静态 UI；
- `local-sqlite`：SQLite Kline/FinData/account/cache/job/run 实现；
- `local-files`：本地 FileObjectStorage；
- `local-wiring`：local profile 的依赖绑定；
- `webui`：本地前端资源。

发行物：

```text
jujin
  → TUI
jujin web
  → local web UI
```

### 3.3 jujin-cloud

```text
jujin-cloud/
├─ cloud-api
├─ cloud-runner
├─ cloud-pg
├─ cloud-object
├─ cloud-jobs
├─ cloud-wiring
├─ cloud-migrations
└─ cloud-ops
```

职责：

- `cloud-api`：BFF 调用的 internal API；
- `cloud-runner`：durable job 消费；
- `cloud-pg`：PG stores、版本/ingest 实现；
- `cloud-object`：S3 adapter、Postgres object（不再有文件卷）；
- `cloud-jobs`：queue、lease、heartbeat、retry；
- `cloud-wiring`：cloud profile 绑定；
- `cloud-migrations`：PG schema；
- `cloud-ops`：stats/retention/migration/audit CLI。

Cloud API 和 Worker 是两个可独立部署的进程，但可共享 wiring 和 engine-api。

### 3.4 jujin-bff

```text
jujin-bff/
├─ bff-app
├─ bff-auth
├─ bff-agent-client
└─ bff-contract-test
```

职责：

- 外部 App/UI 鉴权；
- 多账号映射；
- 限流；
- SSE 透传；
- 聚合；
- billing 查询适配；
- 不导入 engine Java 类，不直连 PG/对象存储。

BFF 与 Cloud 的唯一契约：

```text
POST /internal/v1/chat/stream
GET  /internal/v1/billing/turns/{sessionId}/{turnId}
```

如果 BFF 不是 Java/Maven，仍然保留独立构建，不强行放进 Maven reactor。

## 3.5 server 不是独立项目，而是部署角色

重构后不再保留目标模块 `jujin-agent-server`。

`server` 只表示“面向某个协议的接入进程”：

```text
local-web     本地 Web 接入
cloud-api     BFF 内部 API 接入
bff           外部 App/UI 接入
cloud-runner  不是 server，它是后台任务消费者
```

当前 `jujin-agent-server` 拆分归属：

```text
server/web          → jujin-local/local-web
server/analysis     → engine-api / engine-core 的共享装配
server/scheduler    → engine-ports + local/cloud scheduler adapters
server/watch        → engine-abilities + host adapter
server/command      → engine-abilities + host adapter
server/app/settings → local-settings / cloud-settings
```

Cloud 和 Local 不再共享一个“server 模块”，而是共享 engine 的 use case 和
端口；各自写自己的薄接入层：

```text
local-web  → engine use cases
cloud-api  → engine use cases
```

BFF 仍独立：

```text
bff → contracts/HTTP → cloud-api
```

因此：

```text
cloud-api 是 cloud 的 HTTP 接入
cloud-runner 是 cloud 的后台执行器
server 不是项目名
```

## 4. 强制依赖规则

```text
engine-model      → 无内部项目依赖
engine-ports      → engine-model
engine-core       → engine-model, engine-ports
engine-market     → engine-model, engine-ports
engine-quant      → engine-model, engine-ports, engine-market
engine-content    → engine-model, engine-ports
engine-account-*  → engine-model, engine-ports
engine-analysis   → 上述领域模块
engine-abilities  → engine-api, engine-analysis, domain modules
engine-connectors → engine-model, engine-ports + HTTP 客户端
engine-api        → engine 内部模块
engine-testkit    → engine-model, engine-ports, engine-api
```

跨项目：

```text
jujin-local  → jujin-engine
jujin-cloud  → jujin-engine
jujin-bff    → contracts / HTTP only
local        !→ cloud
cloud        !→ local
cloud        !→ server（旧 local HTTP 模块）
bff          !→ engine/cloud 的 Java 实现
```

新增自动守卫：

```text
scripts/check-project-boundaries.sh
```

至少检查：

- engine 不得 import `com.jujin.agent.cloud.*`、`local.*`、`web.*`、JDBC、HTTP server；
- local 不得依赖 cloud artifact；
- cloud 不得依赖 local artifact；
- BFF 不得依赖 engine/cloud Java artifact；
- engine 不得依赖 SQLite/PG connector。

## 5. 当前模块映射

| 当前模块 | 目标 |
|---|---|
| runtime | engine-core / engine-model / engine-ports |
| effects | engine-core |
| session | engine-core |
| harness | engine-core |
| indicators | engine-market |
| market | engine-market + engine-connectors + local/cloud data adapters |
| quant | engine-quant |
| judgment | engine-analysis |
| assess | engine-analysis |
| abilities | engine-abilities |
| content | engine-content + engine-connectors |
| ledger | engine-account-ledger |
| account | engine-account-ledger |
| storage/port | engine-ports |
| storage/model | engine-model |
| storage/db | local-sqlite（Cloud 对应实现进 cloud-pg） |
| storage/object | engine port；File→local-files；PG/S3→cloud-object |
| storage/evidence | engine-content port + local/cloud store |
| storage/memory | engine-core port + local/cloud store |
| storage/secret, setting | engine port + local/cloud account adapters |
| server/web | local-web |
| server/analysis/wiring | local-wiring / engine-api composition |
| server/scheduler/watch/command | engine-abilities use cases + local/cloud scheduler adapters |
| app | local-app |
| cli | local-tui |
| cloud/api | cloud-api |
| cloud/runner | cloud-runner |
| cloud/store | cloud-pg + cloud-object + cloud-jobs |
| frontend | local-web/webui；Cloud UI 独立部署 |

## 6. Engine API 面

Local/Cloud 不直接依赖 engine 内部实现包。建议 engine-api 暴露：

```text
EngineFacade
ChatUseCase
DiagnosisUseCase
BacktestUseCase
BatchScoreUseCase
PrecomputeUseCase
DataBackfillUseCase
ToolRegistry
EngineBuilder
```

并暴露端口：

```text
KlineReadPort / KlineWritePort
FundamentalPort / FundamentalStorePort
ObjectStoragePort
JobStorePort
RunStorePort
LlmPort
MarketDataPort
...
```

`engine-api` 不暴露：

- SQLite/PG 实现；
- HTTP Route；
- BFF DTO；
- Freeway boot 类；
- local/cloud wiring。

## 7. 共享契约

新增根目录：

```text
contracts/
├─ external-app.openapi.yaml
├─ agent-internal.openapi.yaml
└─ events/
```

规则：

- BFF 和 Cloud 以 OpenAPI 为事实源；
- 双方各自生成 client/server 类型；
- 不共享 engine DTO jar；
- CI 跑契约兼容性测试；
- 内部 API 变更遵循版本化；
- BFF 不因 engine 内部重构而改变对外协议。

## 8. 构建与发布

根 `pom.xml` 只做开发聚合：

```text
jujin-agent/pom.xml
  modules: jujin-engine, jujin-local, jujin-cloud
```

但每个项目有自己的 parent/version/BOM：

```text
jujin-engine/pom.xml
jujin-local/pom.xml
jujin-cloud/pom.xml
```

建议：

- 新增 `jujin-engine-bom`；
- local/cloud 声明兼容 engine 版本；
- 开发时 root reactor 一起构建；
- 发布时 engine 独立发布；
- local 发行物为 `jujin` 包；
- cloud 发布 `cloud-api` / `cloud-runner` 镜像；
- BFF 独立镜像和版本。

## 9. 配置与数据归属

| 配置 | 归属 |
|---|---|
| engine 行为/typed config | engine |
| `JJ_HOME` / `JJ_DATA` / SQLite | local |
| PG URL、对象卷、Worker lease | cloud |
| 外部 JWT、cookie、限流 | bff |
| 内部 JWT | cloud + bff 契约 |

数据库迁移：

- local SQLite migrations → local-sqlite；
- cloud PG migrations → cloud-migrations；
- engine 不持有 schema/migration；
- 对象存储只由 local-files / cloud-object 实现。

## 10. 测试策略

### engine

- 纯单元测试；
- port contract tests；
- fake ports；
- 不能启动 PG/SQLite/HTTP。

### local

- SQLite integration；
- local HTTP + TUI smoke；
- 多账号隔离；
- `jujin web` 启动测试。

### cloud

- PG integration；
- object storage；
- durable job/lease；
- worker crash takeover；
- data import scale；
- migrations。

### bff

- 外部鉴权；
- internal API contract；
- SSE proxy；
- rate limit。

### umbrella

- BFF → Cloud API → Worker → PG/Object 的 E2E；
- diagnosis/backtest/batch-score/precompute/data-backfill。

## 11. 分阶段迁移

### Phase 0：冻结与基线

- 冻结对象存储功能扩展；
- 记录当前测试基线；
- 建 root 四项目目录和空 aggregator；
- 加 project-boundary 守卫脚本骨架。

### Phase 1：engine-model / engine-ports

- 从 storage/runtime 抽出纯 model 和 ports；
- 保持 package 名不变，先只移动模块；
- engine-core 不引 DB/HTTP；
- local/cloud 仍可编译。

### Phase 2：engine-core / domain

- runtime/effects/session/harness → engine-core；
- indicators/market/quant → engine-market/quant；
- content/judgment/assess/abilities/ledger/account 逐步迁入；
- 用 engine-testkit 提供 fake adapters。

### Phase 3：local 成为独立项目

- app → local-app；
- cli → local-tui；
- server/web → local-web；
- storage/db → local-sqlite；
- storage/object File → local-files；
- `jujin`/`jujin web` 发行包。

### Phase 4：cloud 成为独立项目

- cloud/api → cloud-api；
- cloud/runner → cloud-runner；
- cloud/store → cloud-pg/object/jobs；
- 删除 cloud → server 依赖；
- cloud API/Worker 镜像。

### Phase 5：BFF + contracts

- BFF 搬入 `jujin-bff`；
- internal OpenAPI 契约；
- BFF 只通过 HTTP 调 Cloud；
- contract test。

### Phase 6：清理与验收

- 删除旧 module；
- 更新 root/docs/scripts；
- 运行项目级依赖守卫；
- 运行 local/cloud/BFF E2E；
- engine 独立构建验证。

## 12. 验收标准

每个 Phase 必须保持：

```text
全仓可编译
现有测试通过
无 cloud -> server 新依赖
无 engine -> local/cloud 依赖
无 local -> cloud 依赖
```

最终验收：

0. `jujin-engine` 只产出 library artifact：
   - 无生产 `main()`；
   - 无 `CloudApp`/`LocalApp`/`jujin` 启动器；
   - 无 Docker/local distribution；
1. `mvn -f jujin-engine/pom.xml verify` 独立通过；
2. `jujin-local` 打出 `jujin` 发行包；
3. `jujin-cloud` 打出 API/Worker 两个镜像；
4. BFF 不依赖 engine/cloud Java artifact；
5. 内部 OpenAPI 契约测试通过；
6. 同一份 engine 同时被 local/cloud 使用；
7. cloud 不依赖 local/server；
8. 真实 E2E 走 BFF → Cloud API → Worker → PG/Object。

## 13. 风险与决策点

1. **engine 的第三方/框架依赖**
   - 硬边界只是不依赖 local/cloud/bff；
   - Freeway、日志、HTTP client 等依赖按模块职责评估；
   - 不在四项目拆分阶段强制 engine 移除 Freeway。

2. **共享 connectors**
   - 放 engine-connectors，与 engine-core 的职责隔离；
   - 若未来希望 engine 项目只保留核心，再提升为独立共享库；
   - 这不是四项目拆分的前置条件。

3. **BFF 技术栈**
   - 若 BFF 非 Maven，不强行纳入 reactor；
   - 只放根目录并独立构建。

4. **package 重命名**
   - 不在 Phase 1 做，避免大 diff；
   - 边界稳定后再统一改名。

5. **local/cloud 业务重复**
   - 业务 service 只能存在 engine；
   - local/cloud 允许有 adapter、wiring、HTTP/transport、DB migration；
   - 新增重复业务实现直接由 review 拒绝。

## 14. 当前实施进度

已完成 Phase 0：

- 四项目目录骨架；
- engine/local/cloud 独立 POM；
- BFF/contracts 占位；
- `check-project-boundaries.sh`；
- 重构前 inventory。

已完成 Phase 1 第一切片：

- `jujin-engine/engine-model` 已接收全部纯 `storage/model` 和 `DatedLine`；
- `jujin-engine/engine-ports` 已接收全部纯 `storage/port`；
- `jujin-engine/engine-testkit`；
- 移入 `Market`、`KLineBar`、`KlinePeriod`、`FinIndicator`；
- 移入 `KlineReadPort`、`KlineWritePort`、`ObjectStoragePort`；
- 移入 `FundamentalPort`、`FundamentalStorePort`；
- 移入 `ScheduleStorePort`、`SchedulerLeasePort`、`SchedulerJobPort`、`SchedulerRules`、`CronDelay`；
- 移入账户 secret/setting 端口；
- 移入纯 Evidence model；
- 新增 `jujin-engine-config`，迁入 `AgentConfigLoader`、`StoragePaths`、`EnvCascade`、`StorageLayout`、`DataRootProbe`；
- 新增 `jujin-engine-runtime`，`jujin-agent-runtime` 主实现已迁入，旧模块暂时保留为兼容 facade；
- 新增 `jujin-engine-session`、`engine-effects`、`engine-indicators`，旧模块暂时保留为兼容 facade；
- `AccountContext`、`AccountDirectoryPort`、`WatchlistPort`、`QuoteLookup` 上移到 engine；
- 新增 `engine-account`，上移 `AlertService`、`AlertJson`、`Alert`、`WatchlistDefaults`；
- cloud 直接依赖改为 `jujin-engine-account`，不再直接依赖旧 account；
- `AccountDatabasePort`、`WriteGate` 上移 engine-ports，`LedgerModels`/`AttributionStorePort` 上移 engine；
- 新增 `engine-ledger`，决策账本/归因实现迁入；cloud 直接依赖 engine-ledger；
- cloud 的 session/runtime/effects 直接依赖改为 engine module；
- `AtomicFile` 上移 engine-config，`EvidenceSource` 上移 engine-ports；
- 新增 `engine-content`，内容域上移；旧 content 只保留本地工厂/adapter；
- 新增 `engine-judgment`，纯统计/置信度校准/playbook 生成与 LedgerBackfill 上移；
- 新增 `StrategyMetadata` 窄契约，StrategyPlugin 继承它，judgment 不再依赖 quant 实现；
- 新增 `StockCatalogPort`、`FundamentalsRefreshPort`、`SectorRSPort`，quant 与 market 实现解耦；
- `IndexCatalog`/股票模型/TradingCalendar 上移，quant 整体迁入 `engine-quant`；
- server/app/abilities/judgment/cloud 的直接 quant 依赖切到 engine-quant；
- `EvidenceGateway`/`EvidenceLedger`/`EvidenceAwareAbility` 上移 engine-ports，
  `DataUtils` 上移 engine-config；
- 新增 `engine-harness`，server/app/cloud 的直接 harness 依赖切到 engine-harness；
- `Freshness`/`StoreFormat` 上移 engine-config；
- 新增 `engine-market`：market 的 DataFeed/DataSession/TopicDataResolver/客户端契约与事件上移；
- 新增 `engine-assess`：assess 主实现与 prompts 上移；servers/app/abilities/cloud 直接依赖 engine-assess；
- 新增 `engine-memory`：记忆端口、模型、存储服务与文件仓储上移；
- 新增 `engine-abilities`：能力主实现上移；app/server/cloud 直接依赖 engine-abilities；
- 新增 DataRefreshPort/EventBackfillPort/QuoteFetchPort/FactorArchiveMaintenancePort；
- 新增 `engine-web`：WebSupport、共享 DTO、LLM gate、SSE 与 8 个共享 handler；
- 新增 `engine-app`：SharedAppModule、AnalysisModule、scheduler/watch/command 共享装配；
- 通用 SQL 仓储上移 engine，File/SQLite adapter 绑定收回 local shell；
- cloud 已删除 `jujin-agent-server` 直接依赖；
- 新增 `engine-memory`：记忆端口、模型、存储服务与文件仓储上移；
- 新增 `engine-abilities`：能力主实现上移；app/server/cloud 直接依赖 engine-abilities；
- 新增 DataRefreshPort/EventBackfillPort/QuoteFetchPort/FactorArchiveMaintenancePort，abilities 不再依赖 market/storage 具体实现；
- `DataUtils`、`EvidenceGateway`、`EvidenceLedger`、`EvidenceAwareAbility` 上移；
- 新增 `engine-harness`，server/app/cloud 的直接 harness 依赖切到 engine-harness；
- `Freshness`/`StoreFormat` 上移 engine-config；
- 新增 `engine-market`：market 的 DataFeed/DataSession/TopicDataResolver/客户端契约与事件上移；
- 新增 `engine-assess`：assess 主实现与 prompts 上移；servers/app/abilities/cloud 直接依赖 engine-assess；
- 新增 `engine-memory`：记忆端口、模型、存储服务与文件仓储上移；
- 新增 `engine-abilities`：能力主实现上移；app/server/cloud 直接依赖 engine-abilities；
- 新增 DataRefreshPort/EventBackfillPort/QuoteFetchPort/FactorArchiveMaintenancePort；
- 新增 `engine-web`：WebSupport、共享 DTO、LLM gate、SSE 与 8 个共享 handler；
- 新增 `engine-app`：SharedAppModule、AnalysisModule、scheduler/watch/command 共享装配；
- 通用 SQL 仓储上移 engine，File/SQLite adapter 绑定收回 local shell；
- cloud 已删除 `jujin-agent-server` 直接依赖；
- 新增 `engine-memory`：记忆端口、模型、存储服务与文件仓储上移；
- 新增 `engine-abilities`：能力主实现上移；app/server/cloud 直接依赖 engine-abilities；
- 新增 DataRefreshPort/EventBackfillPort/QuoteFetchPort/FactorArchiveMaintenancePort，abilities 不再依赖 market/storage 具体实现；
- `jujin-agent-storage` 只保留 SQLite/adapter 实现，并反向依赖 engine；
- `engine-testkit` 提供 `InMemoryObjectStorage`；
- `jujin-engine` 可独立 `mvn verify`；
- 保持旧 package 名不变，降低跨模块改造风险。

下一刀：

- `engine-api` 初版 facade；
- 抽出 Job/Run、Evidence、Memory 等剩余端口；
- 消除 `jujin-agent-cloud -> jujin-agent-server`。

## 15. 建议的第一批动作

```text
1. 创建 root 四项目目录和空 aggregator
2. 增加 project-boundaries 守卫
3. 抽出 engine-model / engine-ports
4. 先消除 cloud -> server
5. 再拆 local-app / cloud-api / cloud-runner
6. 最后搬 BFF 和 contracts
```

不建议一次性搬所有模块。先让依赖变正确，再让目录变漂亮。
