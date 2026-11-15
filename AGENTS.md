# AGENTS.md

jujin-agent 工作指南（合并自 CLAUDE.md，细节见文末补充文档）。

## 硬性约束

- **Freeway 框架**（自研 IoC/HTTP/Boot，非 Spring）：只改 jujin-agent，不动框架；框架能力经版本升级获取（当前 `com.jujin8.freeway:*:2.0.0-SNAPSHOT`）。源码 `/Users/dzb/Projects/freeway-core`，测试用例就是 API 文档。快照发布在 Maven Central snapshots 仓库（`https://central.sonatype.com/repository/maven-snapshots/`，POM 已声明），不需要先在本机安装框架；release 仓库只有正式版。
- 优先用 Freeway 原生机制（`freeway-logging.properties`、`Route`、`RuntimeHook`），不绕过框架自造 handler/route。
- **JDK 25+**。
- 代码审查要验证计算逻辑，不只看命名。

## 常用命令

```bash
mvn test                                       # 全部测试（真集成测试，实盘 API 无 mock）
mvn -pl jujin-agent-app test -Dtest=XxxTest    # 单项测试
mvn install -DskipTests                        # 构建全部（升版本号后必须先执行，否则 exec:java 解析不到根 POM）
mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp   # local 后端 :8080
mvn -pl jujin-agent-cloud exec:java -Dexec.mainClass=com.jujin.agent.cloud.CloudApp -Dagent.cloud.jwt-secret=...  # cloud 入口
bin/backend.sh start|stop|status               # 开发后端管理（logs/backend-dev.log）
bin/jujin-agent.sh start|stop|status           # 生产 uber-jar
cd jujin-agent-frontend && npm run dev         # 前端 :3000（/api → :8080）
java -jar jujin-agent-cli/target/jujin-agent-cli-*.jar diag 600519                # CLI（40+ 子命令）
```

其他脚本：`backtest.sh`（回测）、`precompute.sh`（历史因子重算）、`topscore.sh`（评分 TOP10）、`fa.sh`（CLI 启动器）。

**开发环境必须设 `JJ_DATA`**：从仓库直接跑 jar / `exec:java` 时，程序根会解析成构建目录
（`jujin-agent-app/target`），公开数据根随之变成 `target/data` —— 看不到真实行情（18G），
也没有 `market/stocks.jsonl`（5323 只股票目录，实体链接要用）。启动前：

```bash
JJ_DATA=/Users/dzb/Projects/jujin-agent-data/data java -jar jujin-agent-app/target/jujin-agent.jar
# JJ_HOME 保持默认 ~/.jujin-agent（账户/记忆/日志都在私有根）
```

启动日志第一行 `[layout] ...` 会同时给出 `APP_ROOT_IN_BUILD_DIR` 和 `DATA_ROOT_IGNORED` 两条警告，
看到它们就说明 `JJ_DATA` 没生效。`bin/backend.sh` 会自动探测**同级的** `../jujin-agent-data/data`
（需已初始化）并 export，显式 `JJ_DATA` 优先；找不到就直接报错，不静默落回 `<repo>/data`。
规则本身见 `STORAGE.md`「公开数据根」。

**日志**: SLF4J → JUL，统一在 `jujin-agent-app/src/main/resources/freeway-logging.properties`（JUL 别名 DEBUG=FINE）。专用文件：`scheduler.log`、`backtest-trade.log`（回测交易流水，logger `com.jujin.agent.backtest.trade`；路径由 `AgentApp` 以 sysprop 锚定到 `~/.jujin-agent/logs/`——freeway named file 机制在 JUL 惰性初始化下不可靠，应用侧手工挂载兜底）。

## 配置

- LLM key 只认 `LLM_API_KEY`（未配置时 `LlmGateFilter` 对白名单路径返回 503）。
- 模型响应统一走 `AgentReply`（`AgentToolCall` + 内容块/停因/usage）；不要恢复
  `AgentTurn`。LLM 健康状态由 `/models` 探测（`LlmHealthProbe`），不是“client 非空”。
- 唯一配置来源 = `app/AgentConfigLoader.java`（`AgentApp.main` 经 `.config(...)` 注入）：`$JJ_HOME/config.json`（默认 `~/.jujin-agent/config.json`）+ 框架级联 + API key 补齐 + 内嵌默认值（SQLite/CORS，最低优先级）。实现 `AppConfig.keys()` 上报键宇宙（1.5.6 `UnknownKeysHook` 启动期未知键检查依赖它）。
- 各层经容器 `@Value`/注入消费配置，**不 import 配置类**；门控期（容器绑定前）才用 `app/ConfigBootstrap.java` 级联。

## 架构

十五个 Maven 模块，包路径 `com.jujin.agent.*`（**模块名 = 根包名**）。依赖链：`runtime / storage / indicators → session / content / ledger / account → market → quant / assess → abilities → harness → app(umbrella) → cloud(entry)`；`cli` 只经 HTTP 访问后端。

| 模块 | 职责 |
|---|---|
| `jujin-agent-storage` | 表结构 / 迁移 / 读写 / 三个根（`com.jujin.agent.storage.*`，唯一碰 SQLite 的模块；不依赖任何内部模块） |
| `jujin-agent-runtime` | 与框架无关的循环原语，五层：`core` 值类型与模型契约 / `tool` 工具协议 / `context` 上下文压缩 / `event` 事件与流解析 / `loop`（`AgentLoop`）；依赖方向 `loop → {tool,context,event} → core` |
| `jujin-agent-ledger` | 决策账本与归因（`decision_ledger` / `node_attribution`，账户私有库）—— 回填口径与归因维度是业务规则 |
| `jujin-agent-account` | 账户域：账户身份与切换、自选、告警（`QuoteLookup` 取最新价）。私有根 `accounts/` 下的用户偏好 |
| `jujin-agent-market` | 行情数据：SPI 适配器、直连客户端、采集与衍生计算、缓存与服务（原名 `data`；会话/存储/指标/文档已各自独立） |
| `jujin-agent-indicators` | 技术指标计算（MA/EMA/MACD/RSI/KDJ/BOLL + 技术面摘要 + 风险度量）—— 纯计算零 IO，只依赖 storage |
| `jujin-agent-content` | 外部内容与本地文档：抓取（含 SSRF 防护）/ 抽取（HTML、PDF）/ 文档与报告存档 / 本地检索。只依赖 storage |
| `jujin-agent-session` | 会话事件流：seq 续接、三态（exists/visible/live）、按账户分区落盘。只依赖 runtime + storage |
| `jujin-agent-quant` | 选股/评分、五策略（momentum/value/garp/aigu/pullback）、回测引擎 |
| `jujin-agent-assess` | LLM 诊断引擎：AnalyseGraph、分析师、辩论、记忆、PM 档案与置信度校准 |
| `jujin-agent-abilities` | Agent 能力/工具（选股、组合、回测、报告、账本回填） |
| `jujin-agent-harness` | 一轮对话的执行骨架：`TurnRunner`、`TurnFactory`、会话上下文与心跳 |
| `jujin-agent-app` | local 应用壳：共享装配、HTTP handler、聊天、画像，入口 `AgentApp.main()` |
| `jujin-agent-cloud` | cloud 入口：内部 JWT `CloudAuthFilter`、cloud 账户目录、`/internal/v1/*` 别名，入口 `CloudApp.main()` |
| `jujin-agent-cli` | picocli CLI + TUI（Markdown 渲染、审批交互；纯 JDK HttpClient 访问后端） |

**装配**: `FreewayApp.create(AppModule, DbModule, DataModule, AnalysisModule, web.HttpModule, FlowModule, HttpModule)`——前四者与 `web.HttpModule` 在本仓，其余来自 freeway。`web/HttpModule.java` 是**全仓唯一路由注册点**。

**IoC 约定**: `@Inject` 构造器；`.to(Xxx.class)` 不用 lambda；路由/钩子用 `b.contribute(Route.class|RuntimeHook.class).add(...)`；插件用 `@Inject List<T>` 消费（不支持 `Extension<T>`，具名用 `Map<String,V>`）。

**请求级账户**: HTTP 入口 filter 绑定 `RequestContext`；Handler 通过 `RequestAccounts` 取 accountId
（`RequestContext.require()`），**不要用 `AccountStore.current()/currentId()` 隐式取账户**。
客户端传的 `?account=` / `?userId=` 只允许等于当前请求账户，跨账户参数直接拒绝。
异步/线程池任务在提交前捕获 accountId，不能在回调线程里读 `RequestContext`。
存储/服务层同样显式收 accountId：`WatchlistStore.load/update/save(accountId, ...)`、
`PortfolioService.state/execute(accountId, ...)`、`ScheduleService.create/list/cancel(accountId, ...)`。
运行态不保留裸 sessionId 兼容重载；`AccountKeyGuardTest`/`AccountBoundaryGuardTest` 与
`scripts/check-retired.sh` 会拦住回退。

**决策账本质量**: `decision_ledger` 带 `quality/coverage/quality_reason`；失败/降级/
未知质量不进胜率与校准，`confidence=0` 视为未知；`GET /api/ledger/pending` 提供待回填
到期视图。

**存储端口**: `WatchlistPort` / `PortfolioPort` / `SessionStorePort` / `AgentMemoryPort` /
`AccountDirectoryPort` / `UserProfilePort` / `ScheduleStorePort` / `DiagnosisStorePort` /
`DiagnosisMemoryStore` / `AlertStorePort` / `NodeDetailStore` /
`ObjectStoragePort` 由本地实现实现；cloud 用 `jujin-agent-cloud` 的 Postgres 实现以 `.primary()` 覆盖，
业务逻辑不复制。`AccountDatabasePort`/`AttributionStorePort` 让归因账本同一份 SQL 跑
SQLite 或共享 Postgres；`ScheduleLoop` 通过共享 `AccountDirectoryPort` 枚举账户，并使用 owner/TTL 租约认领
（`ScheduleStorePort.claimDue(owner, ttl)`、`renewLease`、`reclaimExpiredLeases`）。
Postgres 连接池/迁移见 `CloudDatabase` 与 `db/schema/cloud*/`；真实 PG 测试由
`JJ_TEST_POSTGRES_URL` 启用。`cloud_session` 已拆成 `cloud_session_event` 逐事件表，
跨副本 seq 由 `SELECT ... FOR UPDATE` 会话行锁分配，不再写单行 JSONL。
事件按 UTC 月份写 `cloud_session_event_YYYYMM`；按 `cloud_session_event_month` 映射裁剪读取；
`CloudSessionArchiver` 启动即跑、之后每日归档旧分区（保留月数/间隔可配），
通过 `cloud_archive_lease` 选主，只有 leader 执行归档；leader 归档期间独立线程续租。
cloud 写路径不得在共享 `Database` 上开事务（Freeway 会拒绝其他线程借连接），用单语句原子 SQL。
cloud/DB 测试直连真实 PostgreSQL（默认本机 `jujin8`，`JJ_TEST_POSTGRES_*` 可覆盖），
连接键统一由 `CloudPostgresConfig` 定义，测试默认值只在
`src/test/resources/postgres-test.properties`；不再使用 H2。多副本会话闸/取消/卡住通知走
`TurnLeaseStore`（cloud Postgres），审批授权走 `ApprovalGrantStore`；`TurnQueue`/
`SteerMailbox` 通过 backend 端口支持 cloud Postgres 跨副本读取；`AsyncTurns` 的运行登记
走 `AsyncRunningStore`（每 3 分钟续期），全局并发由 `AsyncSlotStore` 控制，队列上限由
`cloud_turn_queue_state.queued` CAS 保证。诊断记忆/预警/节点明细也走端口；分析师缓存
与节点明细缓存按 `accounts/<id>/diagnosis/...` 隔离，不能再跨账户复用。
报告草稿/存档、文档抽取正文、投喂箱都走 `ObjectStoragePort`（bucket `accounts`，
key `<id>/reports|documents|inbox/...`）；本地是文件系统，cloud 当前落共享 PG
`cloud_object`，后续可换 S3/OSS 适配器。文档索引元数据落账户库 `document_index`，报告索引落 `report_index`
（本地 SQLite / cloud Postgres），不再用对象 JSONL 读改写或每次列对象；
`ReportStore` 的 `Saved` 返回对象键而不是 `Path`。两个 store 提供
`audit(accountId)` 只读一致性校验（缺失/孤儿/哈希/字符数），不自动修复；
`content-audit` 每日 04:00 遍历账户，默认先做安全修复（可配
`agent.scheduler.content-audit.repair=false`），再审计并对剩余问题发
`ContentIndexAlert`/Webhook；`IndexRepair` 默认 dry-run，显式 apply 才变更，
apply 记录落账户库 `index_repair_log`；`GET /api/content-index/repairs`
支持 `limit/offset/code` 查询当前账户记录，前端 `/content-index` 展示并筛选；
文档/报告索引可经 `/api/content-index/{documents,reports}/export` 导出 NDJSON/JSON，
支持 `fields`、`kind`/`indexed` 筛选、`includeBody`、`gzip`、`from/to` 时间范围与
`limit/offset` 分页（JSONL 用响应头给分页元数据）。

**文档读取**: `read_document` 的 PDF 分支走 `PdfBoxTextExtractor`（PDFBox 3.0.8，
32MB / 200 页 / 30s，只抽嵌入文字）；扫描件无文字走 `PdfOcrExtractor` 降级，
当前绑定 `UNAVAILABLE` 占位（视觉模型未接入），未配置/识别为空/OCR 失败都显式说明，
不返回空正文。office（docx/xlsx/ppt）仍需先转换。

**工具结果契约**: `Tool.invoke` → `ToolResult(status, text, succeeded, failed)`；
`AgentLoop` 只走这个入口，`Outcome.toolRuns` / `ToolFinished` 带结构化状态。
Phase 2a 已迁 9 个副作用单操作（memory_write/forget、add/remove watchlist、setup_profile、
schedule_create/cancel、save_report、run_cancel）：失败分支显式 `FAILED`。
Phase 2b 已迁批量：`refresh_data`、`holding_review`、`recompute_factors`、多 code 自选
返回 `PARTIAL` + 真实计数。Phase 2d 已迁 `deep_diagnosis`：分析师覆盖完整才 `OK`，
覆盖不足或部分 code 失败 `PARTIAL`，全部降级/失败/无有效分析师结论 `FAILED`。
Phase 2c 已迁只读/搜索：`get_quote`/`web_search`/`web_fetch`/`doc_search`/
`read_document` 源不可用 → `FAILED`，空结果保持 `OK`；`get_daily_briefing` 缺节 → `PARTIAL`。
其余只读默认 `OK`、异常 `FAILED`。
`toolFailures` 是旧计数（审批未执行也算"未完成"）——**新判断用 status/toolRuns，
不要再用它区分失败与审批**。

### 数据层要点

- 两条通道：直连客户端（每类自带 HTTP/TCP）+ `SourceAdapter` SPI → `DataFeed`（并行采集、可信度合并、故障转移、健康感知路由；`/api/datafeed?detail=adapters` 查看）。
- 20 个适配器在 `DataModule` 注册，降级优先级排列；核心类型 `DataCategory`/`DataTopic`(13 个)/`DataItem`。
- **字段级源组合**：K 线 = 腾讯真实价 + 东财真实成交额（`KLineAmountEnricher`，CDN 封锁时降级 VWAP 估算）+ 复权因子（`AdjFactorBuilder`：东财分红事件全集 × 新浪 qfq 区间幅度）；新闻 = 财联社 + 巨潮 + 东财；财务 = 东财 datacenter + Infoway 交叉。
- **K 线方案 A**：`KlineStore` 存不复权真实价（永不漂移），`AdjFactorStore` 存复权因子变化点（东财事件 × 新浪幅度合并推导；幅度源不可用或序列不健全时**不写盘**，见 CHANGELOG 2026-10-16），读取时转前复权。**新分红只需追加因子点，K 线零重采**。
- **写入质量闸**（`KlineStore.sanitize`）：丢周末行 / CN 显式假日行（2021–2029 编表区间，指数日历实证）/ 垃圾量能 / 非法日期；周/月线量能上限按周期放大（×6 / ×26，防高成交股票聚合 bar 被单日闸静默丢弃）。周线口径 = **真 ISO 周**（周一为首；`TencentFqKLineAdapter.aggregate` / `TechnicalSummary.computeWeekly` / `SinaKLineAdapter.aggregate` 三处统一，2026-10-19）。
- 东方财富 `push2.*` 子域间歇性被 CDN 拦截——相关客户端各自独立 HttpClient + 3 次重试；板块兜底走腾讯 `qt.gtimg.cn`。
- **列名映射的坑**：读侧按 `camelToSnake(属性名)` 匹配列标签，而**数字边界不插下划线**——属性 `drawdown60d` ≠ 列 `drawdown_60d`，匹配不上即**静默取默认 0**（primitive 不报错）。含数字的属性一律 `@Column("真实列名")` 显式点名；写侧 round-trip 测试必须逐字段断言（漏断言＝缺陷漏网，见 `MarketDailyStoreTest`）。
- 持久化布局（三根 + 五个公开库 + 私有根树）详见 `STORAGE.md`；全部缓存可按 `asOfDate` 过滤（防未来数据泄漏）。

### 对话链路（聊天侧）

- **提示词**：`harness/prompt/ChatPrompt` —— 静态正文 `CORE` + 每轮追加的 `ChatContext`
  （今天/账户/画像/记忆）。静态必须逐字稳定（exact-prefix 缓存），**改动态内容不要动 CORE**。
  上下文由 `ChatContextSource` 提供（接口在 harness，实现在 `app/analysis/ChatBackground`）——
  harness 不认识画像/记忆的具体 store。模型侧经 `AgentModel.withSystemPrompt` 逐轮换；
  `TurnExecution` 是单例，**别在构造期取日期**。
- **长期记忆**：`storage.memory.AgentMemoryStore`（`accounts/<id>/agent-memory/memory.json`，
  300 条上限，中文二元组检索）＋ `abilities.memory.MemoryAbility`（三个工具）＋
  `MemoryExtractor`（回合末抽取，两道闸：信号词门槛 + 字面兜底）。
  开关 `agent.memory.inject` / `agent.memory.extract` 正交，都不影响工具本身。
  **注入用 `injectForPrompt`，不要退回“最近 N 条”**：preference/decision 常驻
  （30 条 / 2000 字；超限保留最早 4 条 + 最新 26 条并显式提示），fact/note 只取最新 6 条。
  **近义合并**：`remember` 会并掉同一件事的两种说法（数字/否定词不同绝不并；保留长正文与旧 id）；
  存量清理用 `consolidate(accountId, dryRun)`。字面去重保留小数点（1.5% ≠ 15%）。
  **数字修正**：同一句式不同数值（上限 20%→10%）覆盖旧值（只 preference/decision；数字抹成 `#`
  后必须完全相等）；事实不覆盖（不同标的）。修正文本先去掉「（原 20%）」这类变更说明，
  `不超过/不高于/上限为` 归一后再比；抽取提示词也只写当前值。
  **语义补漏**（`MemoryReranker`）：词法命中 ≤4 条、且查询是约束类时追加 1 条 **decision**
  （候选只收 decision；默认关：关 0.96/0.83，开 0.98/0.81）；0 条不调用，失败退回词法。
  默认关的理由与再测门槛写在类注释里：真实语料复测通过、P@5≥0.80 且 R@5>0.96 才考虑默认开。
  **检索不要退回“命中任一二元组即入选”**：IDF + 相对阈值 0.5 + 数字边界 + 单字兜底
  （仅二元组全空且查询 ≥4 字）；标注集 R@5 0.56 → 0.88。
  实体链接在 `abilities.memory.EntityLinker`：名称↔代码，**只认目录里唯一的提法**，
  通用后缀（银行/集团/时代/平安）有歧义不补；目录未加载时退回种子表，不触发下载。
  **抽取只看本轮**（`TurnExecution.currentTurnMessages`）——整段历史喂进去会让每轮重抽旧偏好；
  抽取 payload 必须带**已有记忆**（`digest`），近义重复只能靠模型去重，字面比较挡不住。
- **数字接地**：`harness/guard/NumberGrounding` 把回答里的数字与本轮工具结果做差集，
  缺出处加脚注 + 记 `grounding_warn` 事件。**只在本轮调过工具时跑**（纯对话没有"出处"概念）；
  单个百分比不打扰（多半是推算）；ISO 日期不算数据点（口径，来自系统提示的今天）。
  判据正则复用 `KeyFacts`，不要另写一套。
- **动作接地**：`harness/guard/ActionGrounding` 校验回答里的记忆 ID、工具失败声明、
  删除记忆声明 —— ID 必须在本轮工具结果里；失败声明必须有失败调用；删除记忆必须有成功的
  `memory_forget`。**Phase 3 起按 `Outcome.toolRuns` 的 status 判断**：已迁工具
  （2a/2b/2c/2d 共 19 个，`STRUCTURED_TOOLS`）只看 `OK`/`PARTIAL`/`FAILED`，
  `NEEDS_APPROVAL`/`DENIED` 既不算成功也不算失败；未迁工具保留文本兜底。
  **非动作结果声明**也校验：复述“未知的股票代码 / 抓取被拒绝 / 没有命中结果 /
  没有这个任务 / 未知的任务 id / 没有找到该记忆 / 来源：外部搜索 / 抓取成功 /
  抓取通道未就绪 / 正文可疑 / 已保存这条记忆 / 匹配 N 条记忆 / cron 无法解析 /
  在本地语料中找到 N 条 / 文件已写入 / 已读取文件 / 现价： / 数据覆盖度： /
  回测已提交 / 组合风险（账户： / 每日股票简报”等工具式措辞，或写“工具返回原文：”，
  本轮必须有对应工具结果文本；
  条件句、否定、拒绝转述跳过。抓取“被拒绝”与“超时”证据分开，不能互相顶替。
  动作映射：加入/移除自选 → `add_to_watchlist`/`remove_from_watchlist`；
  创建/取消定时任务 → `schedule_create`/`schedule_cancel`；保存报告 → `save_report`；
  生成报告 → `write_report`/`save_report`；设置/更新画像 → `setup_profile`。
  **update 类**：更新自选 → add/remove；修改定时任务需 `schedule_cancel` + `schedule_create`
  **同时**成功；更新报告 → write/save；更新画像 → setup_profile；更新预警无工具。
  **update 边界**：只读工具不能当写证据；只创建/只取消不算修改；失败结果不算成功。
  删除报告 / 重置画像 / 撤单没有工具，完成态声明直接提示。
  **只读动作（查看/查询）不在表里**：可能由注入上下文或上一轮满足；只读工具也不能当写动作证据。
  **预警和下单没有对应工具**：完成态声明直接提示"当前没有可执行该操作的工具"；
  下单只认模型自己的完成态（句首「已…」/第一人称/「下单成功」），用户持仓描述与条件句不触发。
  **待办与 shell/命令也没有工具**：待办创建/完成、命令执行成功/失败、命令输出/退出码
  这类声明同样提示“无工具/无对应工具结果”，不伪造工具名。
  **同一分句有完成态才算声称**；建议/问句不触发；引用（「已加入自选」）和否定分句
  （没有/未/不能/虚假）也不算，模型抄回的 `>（系统校验）` 脚注先剥掉。
  单独的"已记住"不判假（extractor 可能真写）；脚注 + `action_warn`，不重试不改写。
  全部 **38 类结果声明**见 `docs/tool-result-status.md` 的清单；
  `resultClaimLabels()` + `allResultClaimsAreInventoried` 锁住集合，
  `everyResultClaimWarnsWithoutEvidenceAndPassesWithIt` 参数化逐条验证正反两面；
  英文/印尼语变体复用同一批标签（`Tool returned:` / `Hasil tool:` 等框架也校验），
  新增声明必须同步测试/文档。
  **证据边界**：只认本轮 `ToolRun.toolCallId` 对应的工具消息；历史 transcript 结果、
  空结果文本、审批/拒绝都不算；PARTIAL 不能当整体成功。

### 诊断引擎

- DAG 定义 `graphs/stock-diagnosis.json`（39 节点）。两档：**light**（21 节点，跳过辩论）/ **full**（+ 牛熊辩论 3 轮、中立辩论、观察者、催化剂、风险辩论 2 轮）。
- 7 位分析师（市场/基本面/情绪/新闻/政策/解禁/游资），失败重试 2-3 次，失败输出"暂不可用"。
- PM 终判 5 档决策 + 仓位%（硬上限 `investStyle.maxPositionPct()`）+ 置信度%。3 个 LlmClient：Fast（分析师）/ Deep（管家/计划）/ Thinking（PM）。

### 回测要点（调优结论）

- 择时门控 `TimingGate` 分级拦截新仓（<45 全拦 → ≥75 放行），卖出不拦；**value/aigu 豁免**。
- aigu 无 TIME_STOP（自有退出判断）；硬止损两次实测均负优化（2026-10-19 干净数据：−20% 硬止损全程 −34pp）。
- **调优判据 = 12 起点平移网格**（2026-10-19 起）：单起点连续运行本身即单一路径样本——
  实测按它调参会严重过拟合（弱形态亏损退出单起点 +98%，7 起点中 6 个变差 11~63pp）。
  协议 = 12 起点平移连续运行（2022-10/2022-11/2023-01/2023-04/2023-07/2024-01/2024-04/
  2024-07/2025-01/2025-04/2025-07/2026-01 起，统一终点 2026-10-16）+ 5 年度窗口；
  **12/12 起点不输基线**（minimax 无回退）才采纳；窗口制因"空仓起步可选当期最强形态股"
  系统性偏乐观，只作辅证。
- **当前基线（2026-10-19 退出调优后）**：aigu 12 起点合计 +469pp（基线 +354pp，11 改善 /
  1 持平 / 0 回退）；全程 2022-10→2026-10 **+66.03%**（夏普 0.61 / 回撤 28.3% / 37 笔 /
  胜率 70.3%），基准 +18.53%；5 窗口 +10.21 / +15.24 / +22.37 / +17.63 / −9.40（4/5 盈利）。
  momentum 同区间 +81.15%（150 笔 / 夏普 0.62）不变。※ 调优前基线（全程 +25.39% / 窗口
  +8.31 / +21.30 / −8.88）已被取代（见 CHANGELOG 2026-10-19 下午节）。
- 工程教训：新增 Factor 枚举必须登记 `DATA_DEPS`+`CATEGORY_MAP`（漏登 → 自检 NPE 静默回退 value）；回测结果按 runId 核验（`/latest` 会被并发污染）；**跨数据口径的回测数字不可直接对比**（复权口径/基准指数修复前后）。详见 `docs/strategy-design.md`。
- **选股口径 ≠ 分数排名**：`GET /api/selection/aigu` 把 aigu 实际买入条件（五条件合取，唯一事实源 `AiguPattern`，回测与选股共用）落成清单——`selected`=形态全过（真会买）、`rejected`=分数最高但被闸门拦下的（逐条给出未满足条件）；`/api/batch/scores` 每条带 `aiguPattern`/`aiguFail`。实测 2026-10-20（弱势区门槛 55）：综合分 TOP10 **全部不过闸**，真正可买仅 2 只。
- **aigu 的真实打法 = 强势股回调续涨**，不是"长期横盘→阴出→阳现"（2026-10-20 语义审计）：逆击门控里"阴出"只是可选加分项（20 日腿上涨时回调分为 0，"突破+量能"即可过 50 分线），路线图门控放行高位洗盘/主升，横盘因子权重仅 0.03；实测 37 次入场 250 日位置 ≥70% 占 57%、有半年以上基座的仅 1/37。**别按基座反转的纪律要求它**；口径详见 `AiguPattern` 类 javadoc 的"语义边界"与 `docs/strategy-design.md`。
- **形态还原实验通道**：`aigu-base`（基座反转）/ `aigu-nhb`（新高+横盘）是《艾古理论》量化方案（`docs/aigu-theory-quant.md`）的实验门控——与 `aigu` **同因子权重、只换买入门控**；三个新因子 `AIGU_BASE`/`AIGU_BEAR`/`AIGU_STRIKE` 测"基座→阴出→阳现"；阈值可逐次回测覆盖（`?baseMin=&bearMin=&strikeMin=`，落进结果 JSON）。**非生产策略**，采纳前须过 12 起点网格（12/12 不回退）。基座反转已在 12 起点网格上 8/12 回退 → **否决**；新高+横盘全程仅 +11.59% → 否决。
- **`pullback` = 强势回调续涨（第一方正式策略，2026-10-21 立）**：`aigu` 的真实打法用自己的名字。门控只差两处且都来自因果归因：路线图限定高位阶段 [55,80]（现行 [15,80] 收紧到 [15,45] 即 −37pp → 现行收益来自"放行高位阶段"）+ **缩量回调腿必须存在**（新因子 `AIGU_PULLBACK`；现状里逆击分的回调分只是可选加分项，实测入场群体 84% 无回调）。

### 前端

Vue 3 + TS + Vite 8 + naive-ui + pinia。6 视图（Home/Chat/Backtest/Batch/Sector/Settings）懒加载；4 个 Pinia store（market/diagnosis/ui/notification，通知走 SSE）。

## API

全部路由注册于 `web/HttpModule.java`（~95 条），grep `Route.get/post/delete` 获取精确签名——**勿在本文件维护端点清单**。域分组：行情（`MarketHandlers`）、诊断/量化（`Analysis*Handlers`，CN/US/HK 均带 `/stream`）、画像/聊天/系统。基础设施 `GET /healthz`。

## 待办：真实语料复测（有触发条件）

> **攒够 12 条长会话后，先运行 `scripts/check-real-corpus.sh` 再开始复测。**

- **触发**：真实长会话（每条 ≥8 条消息、≥5000 字符）达到 **12 条**；现在不够，**不要伪造语料**。
  `check-real-corpus.sh` **从这一行读取门槛**（改这里即可，不要改脚本里的数字）。
- **检查脚本**：`scripts/check-real-corpus.sh` —— 只检查、不导出；门槛从本节触发行解析
  （`≥N 条消息` / `≥M 字符` / `达到 **K 条**`），改文档即改门槛；
  `THRESHOLD` / `MIN_MSGS` / `MIN_CHARS` 可临时覆盖，`AGENTS_FILE` 可指向别的文档（测试用）。
  输出当前数量与下一步命令；退出码 `0`=已到线、`1`=未到线、`2`=检查失败
  （缺 python3 / 脚本报错 / 参数非法 / 触发行缺失或格式变了）。
- **够格后按顺序**：
  1. `python3 scripts/export-session-fixture.py --out jujin-agent-harness/src/test/resources/eval/context-recall/real`
  2. 逐条人工确认 `facts`（自动挑的只是候选；结论依赖的数字才算）
  3. `mvn -o -pl jujin-agent-harness -am test -Dtest=ContextRecallEvalTest`
     （P1 跨轮摘要需真模型：`-Djj.eval.digest=true` + 导出 `LLM_API_KEY` / `LLM_BASE_URL` / `LLM_FAST_MODEL`）
  4. 记忆真实语料：≥20 条有机记忆 + ≥10 个真实提问后，再做记忆检索/rerank 复测
- 背景与已跑结果：`docs/refactor-state.md`「上下文压缩评测：接上真实语料」。
- **当前状态（2026-11-12）**：**0/12**；唯一会话 `local/main` 84 条 / 3932 字符，
  距 5000 字单条线还差 **1068 字**（够导出，不够"长会话"触发线）；`check-real-corpus.sh` 退出码 `1`。

## 补充文档

- `STORAGE.md` — 数据模型全貌、目录布局、二进制/JSONL 格式
- `docs/tool-result-status.md` — 工具结果状态（ToolStatus）语义与逐工具迁移矩阵
- `docs/strategy-design.md` — 策略与回测架构、因子体系、校准流程
- `docs/configuration.md` — 全部配置键、默认值、解析机制
- `docs/deployment.md` — 部署说明
- `docs/migration-window.md` — 旧数据迁移窗口、截止日期与迁移点清单
- `CHANGELOG.md` — 架构演进轮次记录（含踩坑与回滚原因）


**账户枚举**: 定时回填/预热走 `AccountDirectoryPort`；`MetricsInvalidationHandler` 只统计当前请求账户。


**心法库**: `PlaybookStore` 依赖 `AccountDatabasePort`，local SQLite / cloud Postgres 共用同一 SQL。
