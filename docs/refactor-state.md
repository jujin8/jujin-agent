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
- D14 评分缓存完成真实验证与收口：缓存键改为逻辑数据版本（local 因子表统计 /
  cloud active ingest），真实 A/B 冷 67.4s、热 7.5s、touch 后 8.9s 且结果一致；
  4 JVM 多进程压测通过；新增真实 WAL checkpoint 回归。详见
  `docs/d14-validation-2026-12-10.md`。
- engine-http-handlers 补 handler 域单测：角色目录、告警/自选、批量状态/停止、
  预计算 reset、历史参数校验、指标、LLM 健康检查与数据源参数校验；复杂回测/诊断/
  内容导出路由继续由 local-http 集成测试覆盖，不改变包结构。
- cloud site config 边界确认：cloud 不持久化用户自定义站点，只提供内置站点
  （当前 Bing），并用 `CloudSiteConfigTest` 钉住“保存明确失败、列表全为 builtin”。
  这是当前部署决策，不是遗漏；外部客户端确有需求时再加 port/route。
- BFF CORS 保持关闭：BFF 是 API-only，当前没有独立域名浏览器客户端；新增
  `BffCorsTest` 钉住普通响应与预检都不返回 ACAO。未来出现独立浏览器客户端时，
  再引入显式 allowlist + token 策略并补放行测试。
- 运行手册 `-pl` 路径纳入 `scripts/check-docs.py`：扫描 README/AGENTS/ROADMAP、
  活跃 docs、scripts 与 GitHub workflows，模块路径没有对应 `pom.xml` 即失败。
- BFF V7 迁移演练完成：归档 BFF 的 V1–V6 → V7 在隔离 schema 上完成备份、
  双重执行、旧表/告警字段/行保留检查及备份恢复；详见
  `docs/bff-v7-rehearsal-2026-12-11.md`。
- 旧独立 BFF 已归档到 `_archive/jujin-bff-2026-12-11`（含未提交改动 patch）；
  新 BFF 已补上账单超时告警（TIMEOUT/告警状态/Webhook）与微信/支付宝支付渠道
  （充值下单、渠道验签回调、充值订单原路退款状态机与微信退款主动回查），新 schema 迁移为 V1–V9（V9 为支付回调事件幂等账本）。
- 新 BFF + Cloud + PostgreSQL + Qwen4/usage 桩真实进程 E2E 已跑通：登录、SSE 聊天、
  充值支付回调、充值原路退款和 usage 账单扣费（0.00014000 CNY）；临时 schema 已清理。
  BFF 在关闭 SSE 前结算，新增回归测试钉住顺序。详见
  `docs/bff-cloud-e2e-2026-12-11.md`。
- 支付宝本地签名桩已跑通：官方 Alipay SDK 生成 RSA2 异步通知，真实 BFF + PostgreSQL
  验签、入账、重复通知幂等和篡改拒绝；退款请求字段/失败映射有单测。未连接真实
  支付宝/微信网关，真实沙箱联调仍待商户凭据。详见
  `docs/payment-alipay-signature-test-2026-12-11.md`。

- 归档 `project-inventory` 与旧 `refactor-state`，当前文档索引收口。

## 3. 守卫清单（verify 阶段 11 道）

标题原先写“五道守卫”，与实际数量不符。当前 `mvn verify` 在根模块跑 **11 道**守卫
（`check-coverage.py` 只在 `-Pcoverage` profile 下可选执行；`check-split-packages.py` /
`check_fqn_edges.py` 由 `check-packages.sh` 内部串联）：

| 守卫 | 作用 |
|---|---|
| `check-retired.sh` | 已退场符号/依赖方向的静态防复活；从真实主源码根扫描，目标为空即失败 |
| `check-guard-cwd.sh` | 守卫自身的 cwd/空目标回归自测（防 false-green） |
| `check-project-boundaries.sh` | engine/local/cloud/bff 项目级依赖方向 |
| `check-deps.py` | 全部 reactor 模块的 main/test 直接依赖、scope、死依赖 |
| `check-cycles.sh` | 包级 import 无环 |
| `check-packages.sh` | 领域包方向、端口化、长活落点、业务时钟等 |
| `check-unused-deps.sh` | 外部依赖声明了却不用或未登记 |
| `check-format.py` | 行尾空白 / EOF 换行 / Java 制表符 |
| `check-pom-versions.py` | 模块 POM 不得出现字面依赖版本 |
| `check-contracts.py` | 三份 OpenAPI 与真实 Route/BffRoutes 对齐；BFF 代理白名单（ALLOWED/DENIED）必须存在于 cloud 契约且无交集 |
| `check-docs.py` | 4 顶层工程 / reactor 数 / DAG / 路由 / 分析师数 |
| `check-coverage.py` | 分模块覆盖率下限（`-Pcoverage` 可选） |

守卫统一从脚本自身位置解析 repo root，因此从任意 cwd 调用行为一致；扫描目标
（主源码目录/Java 文件数、schema 表清单、POM 清单）为零时直接失败，不再静默报绿。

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

## 6. 剩余事项

### P1（已完成）

1. engine 文件 store / host path 注入已清零；后续只做 cloud parity 与测试归位。

### 后续 backlog（不在本次重构范围）

> 边界决策：**cloud 是后台 server，不托管 WebUI，也不做 cloud 侧静态站点**。
> WebUI 保持 local-only；BFF 只对外提供 API/SSE/Meta 契约。若未来出现独立域名的
> 浏览器客户端，再单独评估 BFF CORS allowlist 与 token 策略。

当前没有未完成的架构重构 backlog；新增运行手册/命令必须使用真实模块路径，
由 `scripts/check-docs.py` 守卫。

### 生产/联调收口项（2026-12-11）

以下是运行期、生产验证和运营收口，不是结构重构 backlog：

| 优先级 | 收口项 | 状态 | 完成条件 |
|---|---|---|---|
| P0 | 真实支付宝/微信账号联调 | 阻塞：缺商户凭据与公网回调地址 | 按 [`payment-real-account-integration.md`](payment-real-account-integration.md#0-待办清单执行顺序) 的凭据清单与验证步骤完成支付、退款、重复通知和失败路径 |
| P0 | 新 BFF V9 基线 | 已完成 | V1–V8 删除，V9 合并为唯一 baseline；V5 数据、旧 V9 和空 schema 均实跑通过，账本只保留 V9；见 [`bff-v9-baseline-2026-12-11.md`](bff-v9-baseline-2026-12-11.md) |
| P0 | 迁移窗口关闭 | 已完成（2026-12-11 提前关闭） | 运行时自动迁移已删除；旧数据走离线迁移；`check-retired.sh` 改为静态防复活；记录见 [`migration-window-closeout-2026-12-31.md`](migration-window-closeout-2026-12-31.md) |
| P1 | 生产 Nginx/TLS/SSE 验收 | 配置/TLS/HTTP2/聊天 SSE/会话 events SSE 本机真实 BFF+stub Agent 已通过；`/readyz` 限流 + BFF 1s 缓存已加；真实域名/证书/公网待验收 | 真实域名/证书、公网链路、真实 Cloud/Agent 与生产 PG；见 [`nginx-webhook-acceptance-2026-12-11.md`](nginx-webhook-acceptance-2026-12-11.md) |
| P1 | 真实告警 Webhook | 通用外部 HTTPS+HMAC 通过；三家用无效 token 的真实 200+errcode 错误已正确判失败；失败 detail 已脱敏 URL/错误文本；有效企业凭据成功投递待验收 | 企业微信/钉钉/飞书有效凭据逐家验证成功投递、限流/签名和重试；见 [`nginx-webhook-acceptance-2026-12-11.md`](nginx-webhook-acceptance-2026-12-11.md) |
| P1 | `bff_payment_event` 保留策略 | 已完成 | 后台把 90 天前 PROCESSED 事件原子归档到 `bff_payment_event_archive`（V12），归档表永久保留去重键，`claim` 命中归档仍返回 PROCESSED；保留处理中事件；`BFF_PAYMENT_EVENT_RETENTION_DAYS=0` 可关闭，归档计数写维护日志 |
| P1 | 退款人工对账入口 | 已完成 | 密钥保护的 `POST /bff/v1/payments/refunds/reconcile`；可查询渠道或显式确认 SUCCESS/FAILED，见 [`bff-refund-reconcile.md`](bff-refund-reconcile.md) |
| P1 | 支付回调金额/渠道身份校验 | 已完成 | provider 回调金额与订单金额 `compareTo` 一致，不一致 `400 PAYMENT_AMOUNT_MISMATCH` 且不入账；支付宝 `app_id`、微信 `mchid`/`appid` 缺失或不符返回 401；本地签名桩与单测覆盖拒绝路径。真实商户凭据联调仍属 P0 |
| P2 | Cloud full 诊断性能 | 已收尾记录（2026-12-11）：功能可用，历史 546–649s；性能优化待后续复测 + 行为批准 | 环境具备后按 [`cloud-diagnosis-performance-baseline-2026-12-11.md`](cloud-diagnosis-performance-baseline-2026-12-11.md) 跑 3 次，再定轮次/模型/并行策略和发布门禁；当前不做代码改动 |
| P2 | CI 速度与 reactor 合并评估 | 已完成（2026-12-11） | 结论：不合并 37 reactor；真实 Cloud smoke 修复；`KlineWindowBackfillTest` 退避注入后全量测试约 320s → 161s；纯文档变更跳过 smoke；见 `ci-speed-reactor-evaluation-2026-12-11.md` |
| P3 | 真实长会话语料/上下文压缩评测 | 已跑 3 条真实长会话（main/watch/verify-drawdown） | P0 18/18、P1 Qwen4 9/9；未到 12 条触发线，继续积累后再做统计基线 |
| P3 | 准确率基线 | 等待结果到期（约 2027-05-02） | 到期后用 `decision_ledger` 计算方向/超额/校准，不用 0/35 提前报基线 |

### 37 reactor 合并评估结论（2026-12-11）

**结论：不合并。** 37 个 Maven reactor 项目的固定开销实测为：

- `mvn -o -DskipFrontend=true -DskipTests install`（无 clean）：**13.9s**；
- `clean install -DskipTests`：**40.0s**；
- 全量测试（含 PG）：**161s**，其中测试自身约 **140.8s**，测试占约 87%。

合并最多只能压缩 14–40s 的 reactor 生命周期开销，收益上限约几十秒；代价是
engine/local/cloud/bff 的依赖方向、15 个关键模块的分模块覆盖率门、`-pl`/`-am`
增量构建、失败隔离和部署 jar 边界都会退化。当前收益不足以抵消边界损失，因此
**保持 37 个 reactor 不合并**。只有 reactor 数量显著增加、Maven 固定开销占比超过
全量 25%，或出现必须跨模块原子发布的场景时才重新评估。完整数据与评估过程见
[`ci-speed-reactor-evaluation-2026-12-11.md`](ci-speed-reactor-evaluation-2026-12-11.md)。

多副本剩余边界：cloud 当前只注册 diagnosis；回测/批量评分的 cloud handler 未启用，
checkpoint/execution lease 暂不适用。quote universe 在线写/分区滚动、factor archive 旧版本清理/分区滚动已核对完成；
cloud data-backfill 未启用（无 handler），版本化数据面暂不适用；存储统计已提供
`GET /internal/v1/metrics/storage` 只读 JSON 数据端点（Cloud 不托管 UI），详见
[`multi-replica-state.md`](multi-replica-state.md)，不与上述生产收口项混为一谈。

完整优先级清单（含外部阻塞、P2/P3 和暂不适用项）见
[`remaining-closeout-2026-12-11.md`](remaining-closeout-2026-12-11.md)；
逐项剩余风险清单见 [`risk-register.md`](risk-register.md)。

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
bash scripts/check-retired.sh
bash scripts/check-guard-cwd.sh
python3 scripts/check-deps.py
bash scripts/check-project-boundaries.sh
bash scripts/check-unused-deps.sh
bash scripts/check-cycles.sh
bash scripts/check-packages.sh
python3 scripts/check-split-packages.py
python3 scripts/check-format.py
python3 scripts/check-pom-versions.py
python3 scripts/check-contracts.py
python3 scripts/check-docs.py
python3 scripts/check-coverage.py   # 先跑 mvn -Pcoverage verify
```

engine-assess / engine-http-support 的持久化测试现在通过 `@TempDir + StorageLayout` 隔离私有根，
不再写真实 `~/.jujin-agent`；全量 `mvn test` 不需要额外的 `user.home` 参数。
