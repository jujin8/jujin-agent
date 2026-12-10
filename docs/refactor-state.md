# 重构状态与架构基线

> 更新于 2026-12-10。**架构重构已完成**；历史阶段日志在
> `docs/archive/refactor-state-through-2026-12.md` 与更早的
> `docs/archive/refactor-state-history.md`。本文件只记录当前事实与后续 backlog，
> 结构性改名/拆包已冻结。

## 1. 当前结构

```text
4 个顶层工程 / 37 个 Maven reactor 项目

jujin-engine      可嵌入业务 library，22 个叶子模块
jujin-local       local-storage / local-adapters / local-market / local-http / local-app / local-cli
jujin-cloud       cloud-core / cloud-ops / cloud-http / cloud-runner
jujin-bff         独立外部 API-only BFF
contracts         local-app / cloud-internal / external-app 三份 OpenAPI
jujin-webui       npm 客户端，不属于 Maven reactor
```

依赖方向：

```text
jujin-local  -> jujin-engine
jujin-cloud  -> jujin-engine
jujin-bff    -> contracts/HTTP only
```

## 2. 本轮已完成

- 删除全部 48 个源码空目录。
- 归档 Phase 0 盘点、旧架构/审计/实验文档；活跃 README 与运行手册更新到当前路径。
- contracts 拆为：
  - `contracts/local-app.openapi.json`
  - `contracts/cloud-internal.openapi.json`（由真实 Cloud Route 声明生成）
  - `contracts/external-app.openapi.json`（由 `BffRoutes` 校验）
- 新增 `scripts/contract_routes.py`、`scripts/gen-cloud-contract.py`；
  `check-contracts.py` 对三份契约做 owner 对齐。
- 内部依赖守卫改为动态发现全部 POM + 精确 FQN 归属：
  `scripts/check-deps.py`。
- artifactId 统一：
  - `jujin-engine-*`
  - `jujin-local-*`
  - `jujin-cloud-*`
  - `jujin-bff`
- 删除 `jujin-engine-object`；`FileObjectStorage` 迁入 `jujin-local/local-storage`。
- `BuildFreshness` 从 engine-composition 迁入 local-app。
- CloudStartup 不再执行 local SQLite 布局守卫。
- cloud 离线 CLI 拆为 `jujin-cloud-ops`；`cloud-core` 的 SQLite driver 降为 test scope，
  cloud-http/cloud-runner 运行时不带 SQLite。
- Cloud Runner 支持旧 `agent.cloud.run-worker.enabled` alias。
- engine 不再读 `agent.profile`：能力通过注入的 `HostProfile` 获取 host 语义；
  local 的 `LocalHostProfile` helper 移到 local-storage。
- 命名批次一：`local-web -> local-http`、`cloud-api -> cloud-http`、
  `cloud-imports -> cloud-ops`；同步 artifact、package、OpenAPI 生成路径和文档。
- 命名批次二：`engine-web -> engine-http-support`、
  `engine-app-web -> engine-http-handlers`、`engine-app -> engine-composition`；
  BFF `BffPg -> BffPostgres`、`PostgresBff* -> BffPostgres*`；
  `BffInsufficientFundsException` 移到 model；`CloudIngestTopics -> CloudDatasets`；
  `LocalProfile -> LocalHostProfile`。`engine-ports` 保留 hexagonal 术语。
- local HTTP/API 边界整体迁入 `local-http`：`HttpModule`、filter、DTO、
  Setup/Settings handlers 与 settings/setup 服务；local-app 只保留启动/组合/发行，
  setup/settings/local-http 单元测试同步归位。
- cloud importer 实现也迁入 `cloud-ops`，cloud-core/cloud-http/cloud-runner 不再带 SQLite；
  importer 测试迁至 cloud-ops。
- BFF 拆为 `http/json/security/model/port/auth/wallet/billing/storage` 包，
  抽出 `BffProxy` 与 `BffHttpRouter`，virtual-thread HTTP executor 保持；
  产品确认一用户一账户，不做账户切换。
- 新增 `local-adapters`：承载 domain-specific 文件端口实现；已迁入 assess/content/
  quant/market/memory/site 等文件 store，包括 diagnosis/node/memory/profile、backtest/
  portfolio/recommendation/sector history、event backfill checkpoint 与 site registry。
  engine-composition 只绑定 in-memory/空默认实现，local 用 file primary 覆盖；
  local-storage 保持底层存储层。
- `engine-testkit` 现被 cloud-core 与 local-adapters 用于共享 repository contract。
- `SessionStore` 已拆 `SessionRepository`：engine 保留事件流/三态/queue 语义，
  local-adapters 提供 JSONL/meta/queue 文件实现；engine 路径注入已清零。
- 分析师模板收口：删除 `AnalystBase` / `AnalystPreSearch`；`AnalystHooks` 只声明
  角色数据/LLM hooks，`AnalystSupport` 组合 `AnalystRuntime` 执行 analyze/ask，
  7 个分析师与测试桩全部改为组合；`AnalystData` 保留无状态数据工具。

- 归档 `project-inventory` 与旧 `refactor-state`，当前文档索引收口。

## 3. 五道守卫

实际数量会随拆分增加；核心断言如下：

| 守卫 | 作用 |
|---|---|
| `check-project-boundaries.sh` | engine/local/cloud/bff 项目级依赖方向 |
| `check-deps.py` | 全部 reactor 模块的 main/test 直接依赖、scope、死依赖 |
| `check-cycles.sh` | 包级 import 无环 |
| `check-packages.sh` | 领域包方向、端口化、长活落点、业务时钟等 |
| `check-unused-deps.sh` | 外部依赖声明了却不用或未登记 |
| `check-contracts.py` | 三份 OpenAPI 与真实 Route/BffRoutes 对齐 |
| `check-docs.py` | 4 顶层工程 / reactor 数 / DAG / 路由 / 分析师数 |
| `check-coverage.py` | 分模块覆盖率下限 |

`check-deps.py` 的匹配规则：

- 以 `package + 文件名` 建立类归属，不按包前缀猜测；
- main import 必须命中 compile-scope 直接依赖；
- test import 必须命中 compile/test-scope 直接依赖；
- 每个内部依赖至少有一次真实引用，否则报死依赖；
- 动态发现 POM，不再维护模块 alias 列表。

## 4. 静态断言管不到的地方

以下仍需运行期或代码审查兜底：

- 反射/SPI/`DriverManager` 按字符串加载的类；
- IoC 容器装配错误、缺失 binding；
- JDBC driver、SQLite/Postgres URL 前缀；
- 配置文件里以字符串存在的类名；
- WebUI 与 OpenAPI 的生成物漂移（由 `npm run check:api-types` 另管）。

## 5. 白名单怎么维护

`scripts/deps-packages.txt` 只服务**外部依赖**：

```text
artifactId  com.example.package.
artifactId  runtime
```

- 普通 import 依赖写包前缀；
- JDBC driver / SPI / 反射按名字加载的库写 `runtime`；
- 新依赖先加到 POM，再加白名单，否则守卫会拒绝未登记依赖；
- 内部 `jujin-*` 依赖由 `check-deps.py` 负责，不要再写进该白名单。

## 6. 剩余债务（按优先级）

### P1（已完成）

1. engine 文件 store / host path 注入已清零；后续只做 cloud parity 与测试归位。

### D14 缓存验证（2026-12-10）

- 真实 `momentum` 回测 `2026-06-15..2026-07-10`：逻辑数据版本修复后冷跑 67.4s、
  紧接热跑 7.5s，`touch` 数据文件后仍 8.9s 命中；`metrics/records/trades` 逐字段相等；
  4 JVM × 100 轮 × 500 条多进程压测通过。
- 缓存键不再读 SQLite 文件 mtime：local 用因子/技术指标表行数 + 最新 as-of +
  `MAX(computed_at)` + 归档行数，cloud 用 active ingest；缓存格式升到 `v4`。
  回归测试覆盖“同内容仅 mtime 变化仍命中”和“逻辑版本变化必须失效”。详见
  `docs/d14-validation-2026-12-10.md`。

### 后续 backlog（不在本次重构范围）

> 边界决策：**cloud 是后台 server，不托管 WebUI，也不做 cloud 侧静态站点**。
> WebUI 保持 local-only；BFF 只对外提供 API/SSE/Meta 契约。若未来出现独立域名的
> 浏览器客户端，再单独评估 BFF CORS allowlist 与 token 策略。

1. engine-http-handlers 已补纯映射/后台任务单测；其余路由行为继续以 local-http
   集成测试为主，后续只在发现缺口时按 handler 域补测试，不改变包结构。
2. cloud site config 只提供内置站点；除非外部客户端明确需要用户自定义站点，否则不补。
3. BFF CORS 仅在独立域名浏览器客户端出现时启用。
4. 新增运行手册必须使用当前 `-pl <path>`，并纳入文档/契约守卫。

### 本轮结构收口

- main source exact split package = 0，并由 `scripts/check-split-packages.py` 常驻守卫；
- account/ledger/scheduler 完成 model/port/service/rules 分层；
- market model、quant port、cloud 入口包完成归位；
- engine-http-handlers 按 analysis/market/metrics/content/profile/runtime/ledger 分包；
- cloud-core/store 根目录仅保留 `CloudDatabase`；
- 清理重复测试资产并统一测试命名。

## 7. 验证入口

```bash
mvn -o -DskipFrontend=true test
python3 scripts/check-deps.py
bash scripts/check-project-boundaries.sh
bash scripts/check-unused-deps.sh
bash scripts/check-cycles.sh
bash scripts/check-packages.sh
python3 scripts/check-split-packages.py
python3 scripts/check-contracts.py
python3 scripts/check-docs.py
python3 scripts/check-coverage.py   # 先跑 mvn -Pcoverage verify
```

engine-assess / engine-http-support 的持久化测试现在通过 `@TempDir + StorageLayout` 隔离私有根，
不再写真实 `~/.jujin-agent`；全量 `mvn test` 不需要额外的 `user.home` 参数。
