# AGENTS.md

jujin-agent 工作指南。设计取舍见 [TASTE.md](TASTE.md)：默认接口 + 组合，不新增
业务继承；一个概念只保留一个实现。

## 版本称呼

后续对话和文档固定使用这两个词，不再用“单机版/企业版”以外的模糊说法：

- **cloud 版**：`jujin-bff` + `jujin-agent`（cloud profile）+ **PostgreSQL**。
  BFF 负责身份、账户、钱包、支付和 `/internal/v1/*` 代理；Agent 负责会话、工具、
  量化、LLM、计价。私有账户/会话/账本等数据在 PostgreSQL；公开行情仍可由 Agent
  的公开数据根（quote/reference/factor）提供。
- **local 版**：`jujin-agent` 单进程（local profile）+ **SQLite**。公开数据和私有
  账户库都在本地，不接 BFF/PostgreSQL。

简称对应：**bff + agent + pg = cloud 版；agent + sqlite = local 版**。代码里的
`agent.profile=local|cloud` 与这两个称呼一致。

## 硬约束

- **部署拓扑**：固定 **Nginx → BFF → Agent → Provider**。Nginx 只暴露 BFF；
  BFF 用 `BFF_AGENT_URL` 直连 Agent（Agent 端口只在私网）；Agent 只加载
  freeway-cloud 通用能力。**默认不引入 Fleet / 服务注册中心**：只有动态注册、
  自动扩缩容或跨机发现成为真实需求时才启用，不能为了“以后可能”默认加。
  多副本先用 Nginx/固定 upstream 静态寻址；Agent 基础设施调度默认
  `agent.scheduler.infrastructure-mode=auto` 自动选主（`cloud_scheduler_lease`），
  任务级 `cloud_scheduler_job_lock` 防重复执行；`AGENT_SCHEDULER_ENABLED=false`
  仅让本副本永不成为 leader（灰度/隔离）。设计见
  `docs/scheduler-architecture-evaluation.md`。
  双 BFF + 双 Agent 冒烟见
  `deploy/multi-replica/README.md`。Nginx 配置唯一真源是
  `deploy/nginx/jujin.conf`；改入口/SSE/静态目录只改这一份，文档不复制配置正文。
- **Freeway**：自研 IoC/HTTP/Boot，非 Spring。只改本仓，框架能力通过升级获取；
  当前 `com.jujin8.freeway:*:2.0.6`。优先使用 `Route`、`RuntimeHook`、
  `freeway-logging.properties` 等原生机制，不另造路由/启动框架。
- **JDK 25+**。本机 `JAVA_HOME=/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home`，
  Maven 在 `~/tools/apache-maven-3.10.0/bin`。
- **命名**：工具名统一 lower_snake_case（推荐动词_对象），**不加 `tool_` 前缀**；角色 ID 统一 lower_snake_case 并带分类前缀（如 `analyst_technical`）。注册边界由 `NamingRules` 校验，禁止驼峰/短横线/空段。详见 `docs/naming-conventions.md`；角色目录见 `RoleCatalog`（`RoleSpec` / `RoleView`）。
- 审查必须验证计算逻辑与失败语义，不只看命名。
- 文档只描述已落地事实；历史实验和踩坑写 `CHANGELOG.md` / 研究文档，并标注是否退场。
- 受控数字（模块数 / DAG 节点与类型 / 路由数 / 分析师数）由 `scripts/check-docs.py` 在 verify（Jeno `scripts/lint.sh` / Maven `mvn verify`）中比对；改代码后同步改 README/AGENTS。
- **main source 不得出现 split package**：同一 Java package 只能属于一个 Maven 模块；
  `scripts/check-split-packages.py` 在 verify 中做零容忍校验。

## 构建与运行

```bash
# CI / 主验证：Jeno（Freeway 2.0.6 走 Jeno 仓库；jenotml/jeno.lock 固定）
bash scripts/install-jeno.sh             # 首次安装/升级 Jeno CLI
bash scripts/lint.sh                     # 仓库守卫 + 前端检查/构建
bash scripts/build-jeno.sh --test --uber # 全量构建 + 测试（JaCoCo agent）+ 打包
bash scripts/jeno-coverage.sh --skip-tests # 原生 jeno coverage 分模块报告 + aggregate/自定义门禁
# 一键：bash scripts/build-jeno.sh --lint --test --coverage --uber
bash scripts/smoke-agent.sh              # 真实进程冒烟（local）
bash scripts/smoke-cloud.sh              # 真实进程冒烟（cloud，需 PostgreSQL，Jeno 优先）

# Maven 兼容构建（需 Maven 仓库可解析 com.jujin8.freeway:*:2.0.6）
mvn -o -DskipFrontend=true verify
mvn -o -pl jujin-local/local-app -am install -DskipTests
mvn -o -pl jujin-local/local-app test -Dtest=XxxTest
mvn -pl jujin-local/local-app exec:java -Dexec.mainClass=com.jujin.agent.local.AgentApp   # local :8080
mvn -pl jujin-cloud/cloud-http exec:java -Dexec.mainClass=com.jujin.agent.cloud.http.CloudApp       # cloud API 入口
mvn -pl jujin-cloud/cloud-runner exec:java -Dexec.mainClass=com.jujin.agent.cloud.runner.CloudRunnerApp # cloud runner
bash scripts/smoke-nginx.sh              # 生产 Nginx 配置冒烟
bin/jujin.sh start|stop|status           # 开发后端管理
bin/jujin-agent.sh start|stop|status     # 生产 uber-jar
cd jujin-webui && npm run dev            # 前端 :3000
```

- **从仓库直接跑 jar/exec:java 必须设 `JJ_DATA`**，否则公开数据根落到
  `target/data`，看不到真实行情。推荐：

```bash
JJ_DATA=/Users/dzb/Projects/jujin-agent-data/data \
  java -jar jujin-local/local-app/target/jujin-agent.jar
```

  `bin/jujin.sh` 会自动探测同级 `../jujin-agent-data/data`；显式 `JJ_DATA` 优先。
  启动首行 `[layout]` 若出现 `APP_ROOT_IN_BUILD_DIR` / `DATA_ROOT_IGNORED`，说明没生效。
- 日志：SLF4J→JUL，配置在 `jujin-local/local-app/src/main/resources/freeway-logging.properties`；
  `scheduler.log` / `backtest-trade.log` 在 `~/.jujin-agent/logs/`。

## 配置

- LLM key 只认 `LLM_API_KEY`；未配置时白名单外路径由 `LlmGateFilter` 返回 503。
  不再接受厂商 key 别名。LLM / 搜索 / 抓取三个 key 支持**按账户覆盖**
  （`account_secret`），LLM 的模型/主备网关也支持账户覆盖（`account_setting`）；
  保存立即生效，未配置回落 Global `config.json`。搜索/抓取的 provider/base URL、
  数据 key 与 context window/计价等仍全局。
- 唯一配置来源 `app/AgentConfigLoader.java`：`$JJ_HOME/config.json` + 框架级联 +
  API key 补齐 + 内嵌默认值。业务层通过注入消费，不 import 配置类。
- 模型响应统一 `AgentReply`（工具调用 + 内容块 + 停因 + usage），不要恢复
  `AgentTurn`；LLM 就绪状态由 `/models` 探测，不是“client 非空”。
- 单机首启向导在 `/setup`（`/api/setup/*`，仅 local + loopback）：
  `setupRequired` 只等于有效 LLM key 为空（与 `LlmGateFilter` 同源）；状态默认零网络，
  `?probe=1` 才探测；测试接口不落库、不记录 key，换网关时必须显式带 key。

## 架构

4 个顶层工程，共 37 个 Maven reactor 项目；Java 包路径以 `com.jujin.agent.*` 为主，BFF 使用 `com.jujin.bff.*`。依赖主链：

```text
engine-model / engine-config / engine-runtime / engine-ports
  → engine-session / engine-content / engine-ledger / engine-account
  → engine-market / engine-llm
  → engine-quant / engine-judgment / engine-assess / engine-harness
  → engine-memory / engine-abilities
  → engine-http-support
  → engine-composition
  → engine-http-handlers
       ├── jujin-local
       └── jujin-cloud
             ├── cloud-core
             ├── cloud-http
             ├── cloud-runner
             └── cloud-ops

jujin-bff → contracts/HTTP → cloud-http

关键模块：

| 边界 | 职责 |
|---|---|
| `jujin-engine` | 业务核心、ports、web/app 共享装配；不拥有 host 生命周期 |
| `jujin-local` | local-market / local-storage / local-adapters / local-http / local-app / local-cli |
| `jujin-cloud/cloud-core` | PostgreSQL/object storage/JWT/market adapters + shared composition |
| `jujin-cloud/cloud-http` | 内部 JWT、`/internal/v1/*`；入口 `CloudApp` |
| `jujin-cloud/cloud-ops` | 离线 SQLite/JSONL 导入与存储运维 CLI；不被 cloud-http/cloud-runner 加载 |
| `jujin-cloud/cloud-runner` | durable run runner、job handlers；入口 `CloudRunnerApp` |
| `jujin-bff` | 外部认证、钱包/账单、限流、SSE 代理；不依赖 engine/cloud Java |
| `jujin-webui` | 本地 Web 客户端；类型生成当前读取 local `docs/openapi.json` |

其余 `ledger` / `account` / `indicators` / `content` / `session` 按名称即职责。
`jujin-local/local-http/src/main/java/com/jujin/agent/local/http/HttpModule.java` 是 **local `/api/**` 的路由注册点**；cloud 的 BFF 契约由
`jujin-cloud/cloud-http/src/main/java/com/jujin/agent/cloud/http/CloudInternalHttpModule.java` 独立注册，两边共用 `WebSupportModule` 的账户/SSE/LLM 门控基座。
`AgentApp` 组合 `AppModule + DbModule + DataModule + AnalysisModule + web.HttpModule + FlowModule + HttpModule`。

- IoC：`@Inject` 构造器；`.to(Xxx.class)` 不用 lambda；路由/钩子用
  `b.contribute(Route.class | RuntimeHook.class)`；插件用 `@Inject List<T>`。
- 目标部署边界：`App → Nginx → BFF → Agent → Provider`。BFF 管身份/钱包/支付，
  Agent 管执行/LLM/计价/账单；provider key 只在 Agent。

## 不可破坏的边界

### 账户与存储

- HTTP filter 绑定 `RequestContext`；Handler 用 `RequestAccounts` 取 accountId，
  **不得**用 `AccountStore.current()/currentId()` 隐式取账户。
  异步/线程池任务在提交前捕获 accountId，回调线程不读 `RequestContext`。
- 存储/服务层显式收 accountId；运行态不保留裸 sessionId 兼容重载。
  `AccountKeyGuardTest`、`AccountBoundaryGuardTest`、`scripts/check-retired.sh` 会拦截回退。
- 业务只依赖端口（Watchlist/Portfolio/Session/Memory/Schedule/Diagnosis/
  ObjectStorage 等）；local SQLite、cloud Postgres 用 `.primary()` 覆盖实现，不复制业务逻辑。
- cloud/DB 默认直连真实 PostgreSQL（本机 `jujin8`，`JJ_TEST_POSTGRES_*` 可覆盖），
  不使用 H2。cloud 写路径**可以**使用 `db.transaction`（freeway 以 ScopedValue 绑定线程，
  跨语句事务安全）；但要保持事务短小，避免长事务占满连接池（默认 max=20），
  能用单语句原子 SQL 的场景优先单语句。
- 报告/文档/投喂箱走 `ObjectStoragePort`；索引元数据落 `document_index`/`report_index`，
  不靠列对象或 JSONL 读写。索引审计只读；`IndexRepair` 默认 dry-run，apply 才变更并记账。
- 数据字段含数字时读侧列名映射容易静默取 0（`drawdown60d` ≠ `drawdown_60d`），
  必须用 `@Column` 显式点名并做 round-trip 断言。
- K 线存不复权真实价 + 复权因子变化点；因子源不健全时**不写盘**，读取时转前复权。

### 工具与对话

- 工具结果只走 `ToolResult(status,text,succeeded,failed)`；`AgentLoop` 用 `Outcome.toolRuns`，
  新判断看 status，不用旧的 `toolFailures` 区分失败/审批。
- 跨轮工具台账：`tool_ledger` 内部事件持久化摘要 + evidenceId + 原始结果；
  下一轮只注入摘要，不把旧工具正文塞回历史；需要原文时调用 `get_tool_evidence`。
- 工具表在会话内稳定：`get_tool_evidence` 常驻（能力池非空时），不要按台账空/非空动态增删。
- 压缩后仍超预算/压缩器失败要写 `context_rebuild`（required/failed），下一轮只做
  ≤12k 字符的有界交接（最近对话 + 摘要 + 关键数字）；不重放旧工具原文，不自动 replay；
  连续失败 3 次后停止自动重建，提示开新会话。
- 输入接纳：user 消息只能在抢到会话闸后写；steer 用 `STEERED/QUEUED/STARTED/REJECTED/UNKNOWN`
  结构化表达归宿，UNKNOWN 不自动重发；BFF 聊天不自动重试已派发请求。
- HITL：ASK 批次在**执行前**暂停为 `HITL_PENDING`；只执行用户批准的精确 call，不重放原 prompt；
  待审批期间拒绝新输入；整批决策才 resume；过期卡不得续流。
- 记忆：每条有 scope（account/portfolio/symbol/session）与来源/时效；去重、数字修正、
  近义合并只在同 scope+同标的进行。默认 system prompt 只注入有界索引，正文用
  `memory_read(id)`；过期条目不得参与检索/注入，但可读审计。新增 symbol 事实时写清
  6 位代码，不要引入向量库/embedding。
- 事件盯盘：内部事件只当不可信线索，先合并/去重/限流再复核；复核轮只读
  （读/联网放行，写与 ask_user/deep_diagnosis 拒绝），事件 JSON 只进 user 消息的
  untrusted 边界，不进 system prompt。不要恢复公网 webhook 入口；单账户最小间隔 5 分钟、
  每日上限 20 次，达到上限要显式记录跳过。
- 会话状态：`GET /api/sessions/{id}/status` 只读现算，不落第二份状态；队列出队必须
  `claim` + `settle`，流启动失败用 settle(false) 回队首；旧 claim 不得改新队首。
- turnId：每轮在抢到会话闸后生成稳定 id（SSE 入口显式传入同一个值）；会话记录器绑定后
  message/工具/模型/状态事件都带 `turnId`。HITL resume 是新轮次，不复用暂停轮；
  steer 挂当前活动轮；历史 API 与 `/api/chat` 响应也要带回，前端不得靠顺序猜归属。
- cloud 的 `deep_diagnosis` 由 `cloud_run_job` durable queue 交给
  `diagnosis.full`，由 `CloudRunnerApp` 执行：API 只入队，Runner 用
  `SKIP LOCKED` 领取、心跳/租约、重试。当前 cloud runner 不注册
  backtest / batch-score / precompute / data-backfill handler，文档不得宣称已支持。
- 公共数据迁移：参考 `docs/public-data-migration.md`；Phase 1b/2/3 已导入 reference payload、`fin_data`、`quote.bars/adj_factor/daily_universe`
  与 factor v2 compact payload；cloud 通过 active ingest 读取；precompute 已使用
  FactorWriteSessionPort 做 factor/tech 双 version 原子 promote；K 线/复权因子/新闻/公告/估值/两融/资金流/一致预期/板块在线写入均已端口化；
  cloud 写 active ingest，local 写 SQLite cache；ingest 生命周期清理走
  `CloudDataRetention`（active + 最近 N 版）；factor archive 可通过
  `FactorArchiveImporter` 按年导入并按 as_of 年份路由；cloud 对象存储按
  `agent.object.type=s3`（或配置 `agent.object.s3.endpoint`）走 S3，否则落 PostgreSQL
  `cloud_object`（BYTEA）；`agent.object.root` 只属于 local 文件根，不再是 cloud 配置；
  `CloudStorageStats` 提供容量概览；`CloudDataRetention`
  支持 archive 与 dry-run，`CloudBarPartitionManager` 负责 bars 年分区滚动；`CloudStorageStats` 提供容量概览；
  `ScheduledTasks.cleanup` 通过 `PublicDataMaintenancePort` 自动清理旧 ingest；
  `CloudBarPartitionMigrator` 支持 default 年分区迁移；对象卷恢复演练脚本 `scripts/restore-drill.sh`；PostgreSQL 演练脚本
  `scripts/postgres-restore-drill.sh`；服务恢复后 smoke 用
  `scripts/restore-smoke.sh`；生产恢复顺序见 `docs/backup-restore.md`；禁止长期双主写入。
- 长任务结果：`run_status` 只给状态+摘要；完整正文写对象存储，用
  `run_result(runId, offset, maxChars)` 分页取（默认 4k/上限 8k）。不要把全文塞回主上下文，
  也不要把摘要冒充全文（对象缺失必须明确说明）。
- 定时任务：连续失败计数 `failure_count`，第 n 次失败按 `5s × n` 退避，连续 3 次自动停用；
  恢复只能显式走 `POST /api/schedules/{id}/resume`（清零计数），不要让模型自行恢复；
  删除任务要归档 `schedule-<id>` 会话，不物理删历史。
- 独立问题：`ask_user` 只记录 `question_requested`，不阻塞循环、不进入审批、
  不把会话改成 `AWAITING_USER`；问题/回答状态从事件流折叠，回答写一条 user 消息，
  只有显式 `continue=true` 才启动下一轮，Stop 不自动续跑。
- fork/rewind：P3 评估结论是暂不做虚拟分支/可写 fork；若做只读对照，必须用独立
  session 快照 + 服务端 `SESSION_READ_ONLY` 写闸，不复制工具副作用/台账/账单。
- 会话“删除”实际是归档：默认历史隐藏 `visible=false`，运行中/有排队输入拒绝归档，
  数据与事件保留；归档固定 `main` 后必须使用响应里的 `nextSessionId`，不能继续写 main；
  恢复入口 `POST /api/chat/session/restore` 只改可见性，不重写事件；
  永久删除入口 `DELETE /api/chat/session/permanent` 只允许已归档、无运行/排队且
  `confirm=true`，cloud 必须连月分区归档表一起删；cloud 的月分区事件保留归档
  不等于用户会话归档。
- 工具声明 `freshness()`：实时数据 TTL=0，过期后摘要不再进入默认台账，必须重新调用；
  台账与按需展开都显示 `freshness/ttl/age/state`。
- 过期证据必须打 `tool_freshness_alert` 会话事件并记 WARN；同一 evidenceId 每个会话只告警一次。
- 监控面板看 `GET /api/metrics/tool-freshness`：会话级 healthy/warning/critical、
  当前过期证据数、历史告警数与最近告警时间；该接口只读聚合，不另存监控状态。
  前端入口 `/monitor`（`MetricsView.vue`），15 秒轮询，critical/warning 在页面顶部醒目展示。
- `ChatPrompt.CORE` 是逐字稳定的静态提示词；动态日期/账户/画像/记忆只追加，不改 CORE。
  `TurnExecution` 是单例，不要在构造期固化日期。
- 长期记忆：注入用 `injectForPrompt`，抽取只看本轮消息；开关
  `agent.memory.inject` / `agent.memory.extract` 正交。数字修正只覆盖
  preference/decision，事实不覆盖。
- 接地：`NumberGrounding` 只在本轮调过工具时运行；`ActionGrounding` 的证据只认本轮
  `ToolRun.toolCallId`，历史结果/空结果/审批拒绝不算。失败声明、删除记忆、写操作等
  必须有对应成功工具；完整声明清单见 `docs/tool-result-status.md`。

### 诊断与回测

- 诊断 DAG：`graphs/stock-diagnosis.json`，共 46 节点（31 activity / 5 parallel / 4 exclusive / start·end 各 1），另有 4 个 inclusive 汇合；activity 含 light 专属的 assumptions_light；light/full 的可达子图由 mode 路由；7 位分析师。
  PM 终判 5 档 + 仓位硬上限 + 置信度；`confidence=0` 是未知，不是 0%。
- 决策账本 `quality/coverage/quality_reason`：失败/降级/未知不进胜率与校准；
  未回填不是 0% 收益。
- 回测四策略：momentum/value/garp/aigu。`aigu` 真实打法是强势股回调续涨，
  不是基座反转；`aigu-base`/`aigu-nhb`/`pullback` 已否决并从生产注册/代码移除。
- 调优判据是 **12 起点平移网格**（12/12 不输基线），单起点数字只作参考；
  当前基线与口径见 `docs/strategy-design.md` / `CHANGELOG.md`。
- 择时门控只拦新仓、卖出不拦；value/aigu 豁免。回测结果按 runId 核验，
  `/latest` 会被并发污染。新增 Factor 必须登记 `DATA_DEPS` + `CATEGORY_MAP`。

## 系统提示词

- JSON 系统提示词统一走 `SystemPrompts.system/user`：`PromptRules.JSON_OUT` 在前，
  角色正文居中，字段上限在尾；不要在 handler 里另拼纪律块。
- 角色正文与用户消息正文从 `resources/prompts/*.md` 经 `PromptMarkdown` 读取
  （`{{name}}` 动态变量），片段由 `PromptSections` 按 name/order 装配；
  缺失资源/未替换占位符直接失败。`PmPrompt`、`PlanPrompt`、`TraderPrompt`、
  `ManagerPrompt`、`AnalystRuntime`/`AnalystSupport`、辩论/催化/假设节点与 `ContextDigest` 的上下文
  也走 `PromptSections`。
- `ChatPrompt.CORE` 是逐字稳定的静态前缀；日期、周末状态、账户、画像、记忆只追加在尾部。
- 修改提示词必须跑 `ChatPromptTest` / `SystemPromptsTest` / `AnalystPromptsTest` /
  `PromptMessagesTest` / `PromptSectionsTest` / `ContextDigestTest` / `PromptBudgetTest`，
  并说明对缓存前缀和模型行为的影响；
  能用代码保证的确定性规则不要写进 prompt。
- 详细分层与从 Cindy 借鉴的取舍见 `docs/prompt-organization.md`。

## API 与前端

local 路由全部在 `jujin-local/local-http/src/main/java/com/jujin/agent/local/http/HttpModule.java`（161 条注册 / 152 个唯一路径），用 `grep 'Route\.'` 查精确签名；cloud 装配 `CloudInternalHttpModule`（19 条聊天/会话/诊断/账单）+ `CloudClientHttpModule`（86 条核心客户端 API）的 `/internal/v1/*`，不加载 local `/api/**`；
前端请求只走 `src/api/client.ts`：base URL、JSON 头、错误 envelope `{error, code, details}` 解析成 `ApiError(status, code, message, details)`；其他文件出现裸 `fetch` 会被 `scripts/check-api-fetch.mjs` 拦下（`npm run build` 内）。
响应类型由 `npm run gen:api` 从 `docs/openapi.json` 生成到 `src/api/generated.ts`，不要手写重复 DTO；`npm run check:api-types` 防漂移（也在 `npm run build` 内）。
不要在本文件维护端点清单。健康检查 `GET /healthz`。

前端 Vue 3 + TS + Vite + naive-ui + Pinia；6 个视图懒加载，4 个 store
（market/diagnosis/ui/notification，通知走 SSE）。

## 真实语料复测

**当前 3/12 条长会话，不要伪造语料。** 触发线：单条 ≥8 消息且 ≥5000 字符，累计 12 条。
2026-12-11 已导出 3 条真实会话（main/watch/verify-drawdown）并跑过 P0 18/18、P1 9/9；仍按 12 条触发线继续积累。
每次先运行：

```bash
scripts/check-real-corpus.sh
```

退出码 `0` 已到线、`1` 未到线、`2` 检查失败。够格后按脚本提示导出/人工确认
facts/跑 `ContextRecallEvalTest`；记忆复测另需 ≥20 条真实记忆 + ≥10 个真实提问。
细节与历史结果见 `docs/refactor-state.md`；本次实测见 `docs/context-compression-eval-2026-12-11.md`。

## 文档

- `TASTE.md` — 组合优先、少继承、实验不冒充生产
- `STORAGE.md` — 三根、五个公开库、私有根树、数据格式
- `docs/architecture.md` — 目标架构
- `docs/prompt-organization.md` — 系统提示词分层、section/Markdown 装配与迁移边界
- `docs/cindy-prompt-system.md` — Cindy 提示词系统设计观察与可吸收项
- `docs/cindy-conversation-adoption-plan.md` — Cindy 会话机制吸收的实施阶段、验收与暂缓项
- `docs/cross-project-agent-mechanism-review.md` — 同级 Agent 项目机制审视与建议顺序（研究，未排期）
- `docs/refactor-state.md` — 当前重构状态、基线与待办
- `docs/risk-register.md` — 剩余风险清单与已有防护
- `docs/tool-result-status.md` — ToolStatus 语义与逐工具迁移矩阵
- `docs/strategy-design.md` — 策略/回测/因子/调优口径
- `docs/configuration.md` — 配置键与默认值
- `docs/deployment.md` — 部署
- `docs/migration-window.md` — 旧数据迁移截止日期与迁移点
- `CHANGELOG.md` — 最近 17 轮（R50+）的轮次、踩坑与回滚原因
- `docs/archive/` — 更早的重构日志与 CHANGELOG（原文保留，按需检索）
