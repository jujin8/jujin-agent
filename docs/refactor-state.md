# 重构进度与上下文（截至 2026-11-18）

> 这份文件的目的：**新开会话时先读它**，不必重新翻代码与历史。
> 每完成一项就更新对应行与"剩余"段；不确定时以代码与 `mvn verify` 为准。

---

## 0. 当前基线

| 项 | 值 |
|---|---|
| 模块数 | 17（`runtime / effects / storage / indicators / session / content / ledger / account / market / quant / judgment / assess / abilities / harness / app / cloud / cli`） |
| 测试 | `mvn -o -DskipFrontend=true verify` BUILD SUCCESS（数量见构建输出；3 skipped）；覆盖构建护栏 + 上下文压缩离线评测 + 启动守卫 |
| 架构断言 | `scripts/check-retired.sh`（退场符号 + 模块依赖方向）、`scripts/check-deps.sh`（pom 声明 ↔ 实际引用）、`scripts/check-packages.sh`（quant 包依赖 DAG + 端口化债务**零容忍**）、`scripts/check-cycles.sh`（包级互相 import）、`scripts/check-unused-deps.sh`（外部依赖声明了却不用）、`check-packages` ⑦（长活的唯一落点：`full(` 只许在 RunService、abilities 不得裸建线程）、`check-packages` ⑨（提示词装配的唯一落点：`PromptRules` 与 `SystemPrompts` 调用都只许在 `assess/render`，且 render 里装配点 ≥8）、`check-packages` ⑩（图机 `flow` 不得 import 任何节点实现；装配器不得逐个认识分析师）、`check-packages` ⑪（提示词**正文**只许在 `assess/render`，节点包里一个 text block 都不许有）、`check-packages` ⑫（业务日期只来自注入的 `Clock`，`judgment` 与 `assess/store` 不得直接 `LocalDate.now()`）——都绑在 `verify`；**各自的误报边界见下文「五道守卫」** |
| 端口化债务 | **0** —— `abilities` / `app` 主源码对 `storage.db` 表级实现的 import 为 0；基线文件 `scripts/port-debt.txt` 为空，守卫**零容忍**（不是"只减不增"）。里程碑见「M1」 |
| 成品 jar | 以构建输出为准（2026-11-18 实测：app ~21 MB；TUI ~2.0 MB） |

### 构建环境（本机已配好）

- Maven 3.10.0 装在 `~/tools/apache-maven-3.10.0`
- **`JAVA_HOME` 用 Homebrew 的 OpenJDK 25（HotSpot）**：
  `/opt/homebrew/opt/openjdk@25/libexec/openjdk.jdk/Contents/Home`（`brew install openjdk@25`）
- ⚠️ **不要用 IBM Semeru（Eclipse OpenJ9）跑技术指标预计算**：OpenJ9 0.63 的 JIT 会把
  `IndicatorCalc.bollinger` 里的 `BigDecimal` 累加算成 0（第 ~5k 次调用后）。
  实测同版本号 25.0.5.0.3：HotSpot 15,632 行 / 0 失败；OpenJ9 4,418 行 / 3,739 只失败。
  详见"必须记住的约束"第 7 条
- 写进 `~/.zshenv`（HotSpot 优先，Semeru 仅作回退）；brew 镜像已换 USTC（ghcr 在本机只有 11 KB/s）
- **GPG 签名在项目 pom 里关掉**（`maven-gpg-plugin` 的 skip），否则 `mvn install` 会因缺 gpg 失败
- 测试隔离：surefire 注入 `JJ_HOME/JJ_DATA` 指向 `target/`，跑测试不再污染真实家目录
- **本机没装 npm/node** ⇒ 必须带 `-DskipFrontend=true`，否则 app 模块在 `frontend-install` 阶段报
  `Cannot run program "npm"`。后端迭代的完整命令：
  `mvn -o -DskipFrontend=true verify`（`JAVA_HOME` 由 `~/.zshenv` 提供）

---

## 1. 已完成

### R67 审计修复第一轮：安全与数据边界（2026-11-18）

- `WebFetcher` 改为 `Redirect.NEVER` + 逐跳 SSRF 复查 + `InputStream` 有界读取（5MB 硬上限）；
- `/api/runs/*` 与 `run_status/run_result/run_cancel` 按 `RequestContext` 账户校验；结果对象 key 改为
  `runs/<accountId>/<runId>.md`（旧 key 只读兼容）；
- cloud 新增 `PostgresRunStore`（V20）：deep_diagnosis 的 run 状态跨副本共享；
- P0-3 收口：新增 `JobStore` 端口（local `FileJobStore` → `runtime/jobs/`，cloud `PostgresJobStore` + V25 `cloud_job`）；
  回测/批量评分/因子预计算/数据回填的进度、运行标志与取消全部落共享状态；
  `/api/backtest/progress`、`/api/batch/status`、`/api/precompute/status`、`/api/data/backfill/progress`
  可在任意副本查询，跨副本取消在执行边界生效；启动钩子 `agent.jobs.sweep` 把残留 RUNNING 改成 INTERRUPTED；
  执行仍在本副本，分布式互斥与结果正文共享留待下一轮；
- P1-4 收口：LLM 历史重放改为异步 run（`diagnosis.replay`，复用 RunStore），
  路由移出 `/api/backtest`（改为 `/api/diagnosis-replay/*`）；提交前按"股票数 × 交易日"
  估算并限制总预算 60 次完整诊断；结果 JSON 落对象存储，状态/取消跨副本可见；
- P1-8 收口：运行时配置只读容器 `SymbolSource`；`AGENT_SCHEDULER_*` 改为
  `SchedulerEnvAliases`（配置链的一层），删除 `TickFlowClient` 无参构造与
  `AnalystRuntime` 的 static `EnvCascade`；分析师预算 / LLM 并发槽位改由启动钩子
  `analysis.runtime-config` 初始化；`BootstrapConfig` 收敛启动期环境读取，
  新增 `ConfigSourceGuardTest` 守住例外清单；
- P2-1 收口：`App.vue` 的全局 `:deep` 已在 R67 首批改为普通选择器；新增前端样式守卫
  `jujin-agent-frontend/scripts/check-vue-styles.mjs`（接入 `npm run build` 与 Maven
  `frontend-style-guard`），非 scoped 样式里再出现 `:deep/:slotted` 直接构建失败；
- P2-2 schema 层收口：`docs/openapi.json` 改为由路由表 + `ApiContracts` 生成，含
  components/参数/请求体/响应/ErrorBody；154 条操作中 48 条已建模，其余带
  `x-unmodeled` 显式标记；新增 OpenAPI 快照、覆盖率棘轮与 3 组真实响应一致性抽样；
  handler DTO 化、错误 envelope 统一、前端 API client 仍是 P2-2 剩余；
- P2-3 首批拆分：`SessionHandlers`（832 行）按生命周期/队列/审批/问题拆成
  `SessionLifecycleHandlers` / `SessionQueueHandlers` / `SessionApprovalHandlers` /
  `SessionQuestionHandlers`；`ActionGrounding`（894 行）把静态规则表移到
  `ActionRules`，匹配逻辑留 435 行。其余大文件按审计顺序后续处理；
- P2-3 第二批：`TuiMain`（2497 → 2298）抽出 `TuiSessionController`（会话列表/
  切换/历史/状态/队列快照）与 `TuiScheduleController`（定时任务列表/暂停/恢复/
  手动运行/运行历史/补全刷新）；`AgentMemoryStore`（1225 → 1029）抽出
  `MemoryPromptRenderer`（摘要/注入/索引渲染）；剩余 TuiApproval/事件跟随、
  MemoryText/MemoryRanker/MemoryConsolidator 等；
- P2-3 第三批：`TuiMain`（2298 → 1945）抽出 `TuiApprovalController`（待审批读取、
  逐项/批量决策、恢复过程流跟随、`/approvals` 与 `/approve` `/deny` 渲染）；
  `AgentMemoryStore`（1029 → 736）抽出 `MemoryText`（清洗/种类归一/近义判定/
  数字修正视图/切词匹配，`clean`/`normalizeKind`/`kindLabel` 与 `KIND_*` 保留同名委托）；
  剩余大文件：`FactorMath`（按审计暂缓）；其余 P2-3 目标均已拆到编排层尺寸
  （`TurnExecution` 518、`TurnFactory` 354、`TuiMain` 616、`TurnRunner` 538）；
- P2-3 第四批：`LlmClientDefault`（1092 → 569）按审计方向拆成 facade + 四个协作类：
  `LlmRequestBuilder`（请求体形状）、`LlmHttpTransport`（连接池/鉴权/并发槽位/主备网关
  故障转移/响应外壳解析）、`LlmRetryPolicy`（空正文、finish=length 抬预算、400 退回，
  取消不算网络故障）、`LlmResponseParser`（正文 JSON、拒答识别），另加 `LlmChatMessage`
  投影；守卫 `check-packages.sh` 的"等待有上限"断言改为按 llm 包扫描（槽位实现已搬家）；
- P2-3 第五批：`FactorPrecomputeService`（1013 → 488）保留编排，抽出
  `PrecomputeReadinessProbe`（就绪探针）、`MarketContextPrecomputer`（每日市场上下文）、
  `StockFactorCalculator`（单股因子 + 每日快照 + 可交易/流动性门槛）、
  `FactorRowWriter`（边算边写：批写因子、快照按日聚合）、`PrecomputeJobProgress`（运行锁与进度）、
  `PrecomputeCalendar`（交易日枚举）；顺手移除未使用的 `SectorRSService` 注入；
- P2-3 第六批：`AttributionStore`（874 → 399）保留端口实现与跨模块 record 契约，抽出
  `RoleVerdictTable`（立场/判责）、`NodeAttributionTable`（节点耗时与两种聚合）、
  `DecisionLedgerTable`（决策写入/批量/回填/计数）、`DecisionLedgerQueries`（最近/待回填/履历）、
  `InvalidationKindsTable`（失效条件计数）、`AttributionDb`（账户库解析与列值归一）；
- P2-3 第七批：`TurnRunner`（844 → 538）抽出 `TurnHistory`（历史/摘要/引用标记）、
  `TurnHeartbeat`（心跳 + 卡住看门狗）、`TurnContext`（body 上下文，取消改为注入探针）；
  `TurnExecution`（848 → 632）抽出 `TurnTranscript`（历史/rounds/恢复快照）、
  `TurnGrounding`（数字/动作接地 + 记忆沉淀）、`TurnEvents`（HITL/重建/证据事件）；
  构造器 8 → 3（保留 2/3 参与私有全参，其余改 `TurnExecution.builder(...)`，装配与测试同步迁移）；
- P2-3 第八批：`ChatView.vue`（1063 → 573）按审计方向拆出 `components/chat/`：
  `ChatMessageList`（消息/推荐卡/来源/回退横幅/打字与空态）、`DiagProgressBar`、
  `ApprovalCard`（只列 ASK 调用）、`QuestionCards`（草稿留在面板内）、`SessionArchivesModal`；
  订阅与归约抽到 `composables/useSessionStream`（迟到旧轮、resync、断流解锁规则原样保留）；
  `utils/chatState`（类型 + 审批/问题/历史归一）与 `utils/chatFormat`，新增 13 个 vitest 用例；
- P2-3 第九批：`TuiMain`（1945 → 1502）抽出 `TuiReportCommands`（/diag、/bt 与取消、/report、
  /calibrate、/export、/backfill、/audit、/model、SSE 读取）与 `TuiQuestionController`
  （独立问题：列表/回答/撤回/交互式追问；问题不阻塞当前轮的语义集中在一处）；
  测试直接调用的入口保留同名委托；
- P2-3 第十批：`TuiMain`（1502 → 1225）抽出 `TuiBusyInput`（停止/继续/插话/排队提交，
  含 Shift+Enter 识别与 /steer 兜底）与 `TuiQueueFollow`（/continue 后按 lastSeq 跟随队列，
  与 ask() 的 TurnGate 路径差异写在类注释里）；纯函数与枚举留在主类供测试引用；
- P2-3 第十一批：`TuiMain`（1225 → 919）把 `ask` 与 `TurnGate`、`queuedTurns` 一起抽成
  `TuiTurnStream`（提交/订阅/开闸/渲染/排队接力 + 流式期键盘）；`TurnGate` 随类型迁移，
  测试与 `TuiBusyInput` 的引用同步更新；
- P2-3 第十二批：`TurnFactory`（596 → 491）抽出 `TurnSteerInbox`（插话收件/三种归宿判定/
  轮末结算转排队/邮箱取样口）与 `TurnQueueDrain`（停止暂停、恢复、单线程跑空队列、
  写 assistant 收尾）；`mailbox` 字段随收件逻辑迁移，测试入口保留委托；
- P2-3 第十三批：`TurnFactory`（491 → 354）抽出 `TurnInteractive`（同步一轮 / SSE 流式 /
  HITL 恢复 / 异步提交 / 审批过期提示），并把四处重复的收尾规则收敛成 `finish()`：
  失败只写状态、被停止不写正文、成功才写 assistant；
- P2-3 第十四批：`TuiMain`（919 → 880）抽出 `TuiHttp`（连接/账户头/错误文本约定）；
  控制器与测试仍走同名委托；`encode`/`esc`/`extractSessionId` 等纯字符串工具留在主类；
- P2-3 第十五批：`TurnExecution`（632 → 518）把 body 闭包拆成三段协作：
  `TurnSetup`（工具表 + 本轮提示 + 预算重算）、`TurnFreshnessAlerts`（过期证据告警一次）、
  `TurnOutcomeAssembler`（接地/记忆/引用/事件/账单 → Result）；body 只剩准备、跑循环、组装；
- P2-3 第十六批：`TuiMain`（880 → 745）抽出 `TuiRepl`（读行循环 + 命令分发表 + 历史文件），
  Ctrl+C 清行 / Ctrl+D 退出、每条命令后重画状态栏两条契约集中在一处；
- P2-3 第十七批：`TuiMain`（745 → 616）抽出 `TuiCommands`（状态栏/数据面板/启动提示 +
  /run、/run-cancel、/watch、/rewind），查看类命令不再与会话状态机挤在一起；
- P2-4 重复代码收敛：PM 输出规范化统一到 `PmDecisionNormalizer`；因子均值/便宜度统一到
  `FactorScoreUtil`；组合 JSON codec 统一到 `PortfolioCodec`；记忆 decode 统一到
  `EntryCodec`；Duration 解析统一到 `DurationParser`；EastMoney 请求样板统一到
  `EastMoneyHttp`；AbilityContext → 账户/市场统一到 `AbilityContexts`；
  `Ability` 的 legacy 注册路径（`registerInto`/`registryFor`）已删除，测试统一走
  `toolsFor`；Web 的 ledger-aware 入口改为 `toolsFor(ctx, ledger)`；
- P2-5 首批：前端新增 Vitest（10 个纯函数用例，覆盖 `safeHttpUrl`/`escapeHtml`/
  `renderMarkdown`/引用渲染），接入 `npm run build` 与 Maven `frontend-test`；
  JaCoCo `-Pcoverage` 报告 + 关键模块覆盖率门（market 20 / indicators 5 /
  quant 48 / cloud 64）；CI 用 `-Pcoverage clean verify` 生成报告后跑
  `scripts/check-coverage.py`；
  port contract suite（RunStore/JobStore/记忆/组合 × local/Postgres，40 例）与
  `scripts/check-format.py` 格式门（行尾空白/EOF 换行/Java tab）已完成；
- P2-6 收口：第三方版本（sqlite/jsoup/pdfbox/caffeine/jline/postgresql）统一到根
  `dependencyManagement`，模块 pom 无字面版本（`scripts/check-pom-versions.py` 守卫）；
  清理当前文档/源码里的 H2 残留（只保留历史/迁移说明）；jar 大小、测试数等易变数字
  改为以构建输出为准；
- citation 前端只允许绝对 http(s) URL；ChatView/来源卡片不再把 javascript:/data:/相对路径变成可点击链接；
- `FactorStorePort.DATA_VERSION` 上提、`SectorPort` 扩面、`SystemHandlers` 改注入 `NewsPort`；
- `check-cycles.sh` 升级为去注释/字符串的 Python SCC，新增 `check_fqn_edges.py` 补 FQN 盲区；
- `DataFeed` FIRST_HIT 透传 asOfDate；审批授权 cloud 加 `expires_at` TTL（V19），归档清理；
- 自选（V21）、组合（V22）、长期记忆（V23）、画像（V24）全部改用版本号 CAS；
  组合/记忆冲突后重载重放，画像冲突回 409；agent-memory 读缓存加 5s TTL；
- analyst JSON 输出块统一到 `analyst-json.md`，FUNDAMENTALS 三种风格共用骨架；
- 文档数字/模块表/路由数/图节点数与前端 `:deep` 修正；移除 market 重复 sqlite 依赖；
- 测试 2214 → 2317，`mvn -o -DskipFrontend=true verify` 与 `npm run build` 均通过。

剩余（下一轮）：长任务 execution lease、批量结果正文共享、
P2-2/3/4/5 的契约/大文件/重复/前端测试。

### R66 真实语料门禁修复（2026-11-18）

- `check-real-corpus.sh` 适配 AGENTS 当前触发线格式（`≥8 消息且 ≥5000 字符，累计 12 条`）；
- 修掉 `$THRESHOLD（` 被 bash 当成变量名的一部分（Linux bash 5 下报 unbound variable）；
- 机械扫描当前 2/12；仍低于触发线，且这 2 条是否算有效真实语料需人工确认。

### R65 CI 流水线与端到端冒烟（2026-11-18）

- `jujin-bff` 新增 `verify.yml`：PostgreSQL service + `mvn clean verify` + 失败报告/jar artifact；
- `jujin-agent` 新增 `smoke.yml`：local Agent、Cloud Agent、生产 Nginx 配置三条真实进程冒烟；
- 新增 `scripts/smoke-agent.sh` / `smoke-cloud.sh` / `smoke-nginx.sh`，均不依赖真实 LLM 或账户行情；
- 新增手动 `cloud-e2e.yml`：真实 LLM 的 Cloud full 诊断，需 Secrets，SSE 作为 artifact；
- 本地实测三条 smoke 通过；BFF `clean verify` 20 个测试通过；新增 `docs/ci.md`。

### R64 TUI 剩余命令路由回归（2026-11-18）

- 新增 `TuiCommandDispatchTest` 4 例，直接走 `TuiMain.command(...)` 分发层，覆盖
  `/report`、`/calibrate`、`/export`、`/model`、`/data`、`/status`、`/history`、
  `/sessions`、`/use`、`/new`、`/sched resume|pause|run|runs`、`/bt cancel`、
  `/help`、`/clear`、`/quit`；
- `/export` 断言真实写文件并清理；`/sessions`、`/sched` 断言动态 id 进入补全缓存；
- `TuiMain.command` 放宽为包内可见以支持无 TTY 测试；测试 Agent 2210 → 2214。

### R63 Cloud full 诊断并行化与 Nginx 生产验证（2026-11-18）

- 用 `node_attribution` 定位 full 诊断瓶颈：manager 92s、多空辩论 153s、风险辩论 116s；
- 图结构调整：`stage_catalyst` 与 `assumptions` 进入辩论后的并行段，风险三立场按轮并行；
  `assumptions` 只被 PM 消费，移到 `pre_pm_join` 前，plan 不再等它；图节点 40 → 46；
- `AgentLoop` 同批只读工具并发执行；manager 增加 `ask_analysts` 批量追问（预算一次扣、
  每题仍限 1 次/分析师），prompt 要求一次批量提问，减少串行 agent 轮次；
- Cloud full 同账户：基线 546s，首轮并行化 524s；manager 批量追问实跑 77s
  （2 轮/3 工具，原 92–128s）；后续 554s/654s 的慢样本由单节点 LLM 尖峰主导
  （observer 103s、plan 102s、debate 70s），provider 延迟方差仍是主要噪声；
- 生产 Nginx 配置实跑验证：`nginx -t` 通过，HTTP→HTTPS 301、`/internal` 404、
  HTTP/2 SSE 完整 `turn_start → content_block_delta → turn_end`、`x-accel-buffering: no`。

### R62 基础设施调度自动选主与任务级锁（2026-11-18）

- 新增 `SchedulerLeasePort`：local 单进程内存实现总是 leader；cloud `PostgresSchedulerLease`
  用 `cloud_scheduler_lease` 单行 CAS 选主，续租失败即暂停新触发；
- 新增 `SchedulerJobPort`：执行前抢任务锁，运行中续租，写 `cloud_scheduler_run` 跨副本账本；
  锁过期接管时把旧 `RUNNING` 标 `INTERRUPTED`，`finish` 不覆盖已被接管的状态；
- `SchedulerCoordinator` 负责选主/接管/任务包装；`RuntimeWiring` 只保留任务清单，
  `AGENT_SCHEDULER_ENABLED=false` 等价 `agent.scheduler.infrastructure-mode=off`；
- `/api/scheduler` 增加 `mode/leader/owner/leaseExpiresAt/accepting/recentRuns`，
  多副本 standby 也能看到 leader 与最近 run；
- 新增 V18 迁移；Postgres 双副本租约/任务锁/过期接管测试与 coordinator 选主/续租失败测试；
- TUI 补全缓存会话与定时任务 id：启动与 `/sessions`、`/sched` 刷新缓存，
  Tab 补全过程仍不发网络请求。

### R61 D14 评分缓存启用与 AnalystBase 组合化（2026-11-18）

- D14：`ScoringSignalProviderFactory` 调用 `withAppDir`，生产启用 `outputs/batch/cache`；
- 缓存写入改用临时文件 + 原子替换；清理改为按文件写入时间，历史回测的 as-of 缓存不会被 7 天规则误删；
- 新增 `ScoringSignalProviderCacheTest` 2 例，覆盖生产工厂启用与历史缓存保留；
- `AnalystBase` 抽出 `AnalystRuntime` 组合组件：线程绑定会话/输出、LLM 预算/重试、拒答状态、模型指纹和 analyze/ask 模板移入运行时；基类只保留 hooks 与数据工具；
- `check-packages` ⑬ 的分析师预算断言改扫 `AnalystRuntime`；测试 Agent 2190 → 2192。

### R60 BFF 旧计费表 drop 与告警 A1–A3（2026-11-18）

- `V7__retire_legacy_billing_and_alert.sql` 删除无引用的 `bff_billing_reservation` / `bff_model_price`；
- `bff_bill_pending` 增加 `alert_status/attempts/error/next_attempt_at/sent_at`，同一 turn 只告警一次；
- 新增 `AlertPort` + `WebhookAlertSender`：企业微信/钉钉/飞书/自定义 HTTP，签名头与钉钉 timestamp/sign；
- 超时即时投递，失败退避重试；未配置 URL 仅 ERROR 日志并标记 DISABLED，不阻塞计费；
- BFF 测试 16 → 20：Webhook 内容/签名、超时一次、失败重试、重复不推送、旧表已删除。

### R59 Cloud Agent 完整诊断 E2E 耗时基线（2026-11-18）

- 实测 Cloud `600519 mode=full`：**546s / HTTP 200 / 最终 result**，与历史基线 649s 同量级；
- 明确 300s 是过短的客户端超时，不是完整诊断的耗时上限；repeat 同账户同标的命中缓存 0–2s；
- 新增 `scripts/check-cloud-diagnosis-e2e.sh`：生成内部 JWT、默认 1200s 超时、校验最终 `status:"result"`，
  失败时打印最后事件并提示调整超时；
- 文档记录 full 的调用规模与基线；测试 Agent 保持 2190。

### R58 P1-1 提示词去重与角色 ID 收口（2026-11-18）

- 新增 `PromptRules.PM_DECISION_CORE`，DAG PM 与 agent PM 共用一份决策纪律；
- 新增 `PromptRules.ANALYST_JSON`，普通分析师共用一份 JSON 输出块；
- 风险辩论三份提示词合并为 `debate-risk.md`（立场/仓位提示变量化）；
- 沪深/港股/美股交易方案合并为 `diagnosis-trader.md`（市场规则变量化）；
- 删除 `AnalystRole` 的旧 `role_*` 兼容映射；新入口只接受 `analyst_*`；
- 新增提示词去重测试 4 个；测试 Agent 2186 → 2190。

### R57 TUI P2 状态可操作、补全与错误出口（2026-11-18）

- `/status` 在待审批/待答问题/队列/运行中时直接给出可执行命令提示；
- 增加命令与常用子命令的 Tab 补全（不访问网络，离线不卡输入）；
- 旧授权路径的 `postApproval` 错误从 `System.out` 改到当前 Terminal；
- 新增补全测试并扩展状态提示测试；测试 Agent 2184 → 2186。

### R56 回测取消与定时任务运行/暂停（2026-11-18）

- 回测服务增加协作式取消：`POST /api/backtest/cancel?runId=...`，在下一交易日边界停下，状态 CANCELLED、结果不采用；TUI 增加 `/bt cancel <runId>`；
- 定时任务复用 `POST /api/schedules/{id}` 的 `{"paused":true}` 暂停；新增 `POST /api/schedules/{id}/run` 手动运行；
- TUI 增加 `/sched pause|run <id>`，`/sched runs` 保留；
- 路由 149 → 152；测试 Agent 2181 → 2184。

### R55 TUI 长命令安全与翻页（2026-11-18）

- `/backfill` 执行前显式确认，取消不发请求；
- `/diag` SSE 检查 HTTP 状态并显示错误体；同时修掉误把 base 拼两次的路径问题；
- `/audit` 支持 `limit` / `offset` 翻页并给出下一页提示；
- `/sched runs <id>` 查看定时任务运行历史；
- 新增长命令与 `/sched runs` 测试 5 个；测试 Agent 2176 → 2181。

### R54 TUI P1 事件、run/watch 与 HITL 过程流（2026-11-18）

- 补齐 TUI 事件渲染：`diagnosis_node`、`turn_bill`、`context_digest`、`tool_freshness_alert`、`grounding_warn`、`action_warn`；
- 新增 `/run <runId>`、`/run-cancel <runId>`、`/watch`，直接消费长任务与盯盘快照接口；
- 最后一个 HITL 决策触发 resume 时先起事件流跟随线程，恢复轮的工具进度与正文继续显示；
- 新增事件渲染、run/watch 面板与命令、HITL resume 过程流测试 5 个；测试 Agent 2171 → 2176。

### R53 TUI 队列恢复与续订阅（2026-11-18）

- `/continue [sessionId]` 成功后读取 `/status.lastSeq`，从该游标之后重新订阅 SSE；
- 覆盖重启恢复队列和其他客户端排入的队列：排队 user 消息、工具进度、最终回答都会继续显示；
- 队列跑空后自动停止；暂停中或无排队/运行任务时不建立空订阅；Ctrl+C 仍可停止并暂停；
- `GET /api/sessions/{id}/status` 增加 `lastSeq`；
- 新增队列恢复测试 2 个，并在状态测试中断言 `lastSeq`；测试 Agent 2169 → 2171。

### R52 TUI 历史与回退确认（2026-11-17）

- 新增 `/history [sessionId]`：按 turnId 分组显示可见对话，完整展示 turnId，标出最近回退点与隐藏轮数/消息数；
- `/rewind` 执行前打印目标、原因和副作用警告，必须输入 `y`/`yes` 才发请求；默认取消；
- 新增历史面板与回退确认测试 2 个；测试 Agent 2167 → 2169。

### R51 TUI 批量审批与 /approve 简写（2026-11-17）

- `/approvals approve|deny` 省略 callId 或写 `all` 时逐个处理当前批次全部待定调用；
- 新增 `/approvals approve-all`、`/deny-all`；
- 新增 `/approve [callId|all]`、`/deny [callId|all]` 简写，无参数即全部；
- 已决策调用按 `decisions` 过滤/显示，批量循环不会重复提交；
- 新增批量审批 2 个测试；测试 Agent 2165 → 2167。

### R50 TUI 待处理项直接动作（2026-11-17）

- `/approvals approve|deny [callId]` 直接决策待审批调用；只有一个待定调用时可省略 callId；
- `/questions answer <id> <内容>` 支持选项编号/自由回答，`/questions withdraw <id>` 撤回；
- 查看命令附带动作提示；启动摘要仍只提示，不自动决策；
- 新增命令级测试 2 个；测试 Agent 2163 → 2165。

### R49 TUI 启动恢复态与待处理视图（2026-11-17）

- 启动时查询当前会话的待审批/待答问题，只打印摘要，不阻塞输入；
- `/approvals [id]` 显示审批批次、工具、决策和 callId；
- `/questions [id]` 显示问题 id、状态、正文和选项；
- 新增 TuiPanels 2 个视图测试；测试 Agent 2161 → 2163。

### R48 清理废弃非交互 CLI（2026-11-17）

- 删除旧非交互 CLI 启动器及依赖它的回测脚本；
- TUI 文档更名为 `docs/tui.md`，入口统一为 `bin/tui.sh` / `bin/tui.bat`；
- 环境变量改为 `TUI_API_URL`；`tui.sh` 支持 `--session` / `--account`，设置 `TUI_API_URL` 时直接连该地址；
- README、AGENTS、配置文档、历史说明同步去旧名称；
- 测试基线保持 2161。

### R47 TUI 会话生命周期（2026-11-17）

- 新增 `--session <id>`；TUI 默认当前会话为 `main`，不再只在发送后才知道会话；
- `/sessions` 显示当前会话、归档、live、队列/暂停、待确认和停滞标记；
- `/use <id>` 切换已存在会话并显示状态；`/new [id]` 生成本地新会话，下一条消息落盘；
- 发送 `/api/chat/async` 时显式带 `sessionId`，不再永远写 main；
- `/clear` 明确只清屏，不切换/清空服务端会话；
- 新增 TuiSessionTest 3 个 + TuiPanels 会话列表 2 个；测试 Agent 2156 → 2161。

### R46 rewind 端到端测试（2026-11-17）

- 新增 `SessionRewindEndToEndTest`：真实 `TurnRunner`/`TurnFactory`、事件流和 rewind Handler；
- 覆盖活动轮次租约冲突（409 且不写标记）、重复回退（最新投影生效且不复活旧区间）、
  回退后继续对话（模型上下文只含可见历史）；
- 测试 Agent 2153 → 2156。

### R45 回退历史查询与 Web 入口（2026-11-17）

- `/api/chat/history` 返回 `rewoundThroughTurnId`、`rewoundAt`、`hiddenTurns`、`hiddenMessageCount`、
  `rawMessageCount` 和结构化 `rewind`；消息仍是可见投影；
- Web ChatView 读取回退元信息，显示回退横幅；“从此处重问”按钮在运行/流式期间禁用；
- 回退成功后重新加载历史，避免本地视图与服务端投影漂移；
- 新增历史元信息测试；测试 Agent 2152 → 2153。

### R44 rewind 会话租约收紧（2026-11-17）

- rewind 与 `TurnRunner` 共用 `TurnLeaseStore`：先抢会话租约，再复查审批/问题/队列并追加标记；
- 租约期间新轮次抢不到会话闸，消除“刚判 IDLE，下一轮就开跑”的窗口；finally 必定释放；
- 新增活动租约阻塞 rewind、成功后释放租约的测试；测试 Agent 2151 → 2152。

### R43 消息级 rewind（2026-11-17）

- 新增 `message_rewind` 事件与 `POST /api/sessions/{id}/rewind`；
- 只追加标记、不删原始事件：`SessionRewind` 按 `cutSeq` 投影，支持多次回退且不会复活旧区间；
- 历史 API、模型上下文、工具台账、turn 状态、审批/问题折叠都读取可见投影；
- 回退前拒绝运行中、待审批、待答问题、排队、插话和 `AWAITING_USER`；
- Web ChatView 增加“从此处重问”按钮并显式提示副作用不回滚；TUI 增加 `/rewind`；
- 路由 148 → 149；测试 Agent 2143 → 2151。

### R42 TUI P2 事件与文档（2026-11-17）

- `TuiRenderer` 增加 `watch_event` / `watch_review`，盯盘线索与复核失败都可见且只显示摘要；
- 增加 `run_status` / `run_result` 渲染：只显示 runId、状态、进度和分页元信息，不把全文刷进终端；
- `docs/tui.md` 从旧版非交互 CLI 文档重写为当前 TUI 使用说明，移除过期版本号与中间诊断档位；
- TUI 启动现在真正读取 `TUI_API_URL`（含 `/api`），`--base` 仍优先；
- 新增 TuiRenderer 2 个测试；测试 Agent 2141 → 2143。

### R41 TUI P1 收口（2026-11-17）

- 事件流从“按时间戳猜”改为 `TurnGate`：等本次 user 消息出现，捕获 `turnId`，只放行同轮事件；旧轮迟到事件不能污染本轮；
- 新增 `/status [id]`：显示 turnState / running / 待审批 / 待答问题 / 队列 / 插话 / 接收能力；
- HITL resume 处理新一批 ASK，不再停在“已继续”但实际挂起；
- `/sched` 列表带任务 id 与暂停/自动停用标记，新增 `/sched resume <id>`；
- `/diag` 支持 `agent` 模式（`/diag 600519 agent`）；
- 新增 TurnGate 1 个 + 面板 2 个测试；测试 Agent 2138 → 2141。

### R40 TUI 显示校准置信度（2026-11-17）

- `TuiDiagnosis.onResult` 接收校准值、是否应用和样本数；结论行同时显示校准/原始/样本；
- 未校准时显示原始值并明确标注“未校准”，HOLD 不会伪装成校准结果；
- 缓存重放的诊断 result 事件补上校准字段，避免缓存命中时退回只显示原始置信度；
- 新增 TUI 结论行 2 个测试 + 缓存事件 1 个测试；测试 Agent 2135 → 2138。

### R39 TUI 排队后自动订阅（2026-11-17）

- 202 queued 不再立即返回提示符，而是继续订阅同一会话事件流；
- 流式期间 TUI 自己排队（`submitWhileBusy`）的消息在当前轮结束后接力等待，不丢第二条结果；
- 新增 `TurnGate`：只等本次提交的 user 消息出现，忽略回放的上一轮终态；
- 排队期间仍支持 Ctrl+C 停止、`/continue` 恢复暂停队列；
- 排队等待中遇到前一轮审批会停下并进入统一审批流程，不占住输入区；
- 上一轮 `finished` 的 3 秒兜底按轮次代数作废，不会误停接力轮；
- 新增 3 个 gate 单测；测试 Agent 2132 → 2135。

### R38 TUI 回答独立问题（2026-11-17）

- 流结束后读取 `GET /api/sessions/{id}/questions?status=pending`，不依赖 `AWAITING_USER`；
- 支持选项编号、自由回答、`/withdraw` 撤回；回答写 `POST .../answer`（`continue=false`）；
- 审批与问题分开处理；回答模型回答后需用户再发消息，TUI 不自动续跑；
- 新增 `TuiQuestionFlowTest`；测试 Agent 2129 → 2132。

### R37 TUI 账户头透传（2026-11-17）

- `tui --account` 现在作用于对话、SSE、审批、steer、回测/诊断、报告/命令和调度查询；
- `SessionEventClient.stream(accountId, ...)` 真正发送 `X-JJ-Account`，不再只接收参数；
- 新增 SSE header 测试；测试 Agent 2128 → 2129。

### R36 PM 置信度运行时校准（2026-11-17）

- 新增 `ConfidenceCalibrationService`：PM 输出后按同账户、同风格、真实诊断历史拟合
  `ConfidenceCalibrator`，只校准方向性决策；HOLD 不参与；
- `PmDecider` / `AgentDiagnosis` 写入原始、校准后置信度、是否校准、样本数；
- `DiagnosisResult` 同时保留 `confidence`（原始）和 `calibratedConfidence`（校准后），
  事件/API/存储/前端均展示两者；
- 历史样本少于 10 条时原样返回并标记未校准；
- 缓存逻辑版本提升到 `2026-11-17.2`；测试 Agent 2125 → 2128。

### R35 计划与决策语义收口（2026-11-17）

- `ResultAssembler` 在最终结果生成时按决策归一化计划/交易方案；
- 只有 BUY/OVERWEIGHT 且新仓目标 > 0 才保留可执行建仓计划；
- HOLD/UNDERWEIGHT/SELL 或 0% 新仓时，计划和交易方案改写成只含触发/失效条件，
  不再输出分批建仓/买入动作；
- 提升 `DiagnosisFreshness.LOGIC_VERSION` 到 `2026-11-17.1`，避免命中旧计划缓存；
- 新增 `DecisionPlanConsistencyTest`；测试 Agent 2121 → 2125。

### R34 角色定义收敛（2026-11-17）

- 删除 `AnalystRole` 的 `*_LABEL` 常量，展示标签唯一来源改为 `RoleCatalog.label(id)`；
- 删除 `RoleSpec.promptId` 死字段；角色目录不再保存未使用的 prompt 指针；
- 删除各分析师实现里的 `ROLE` / `LABEL` 别名，只保留 `role()` 返回 `AnalystRole` ID；
- 测试 Agent 保持 2121。

### R33 角色决策边界修正（2026-11-17）

- `position` 固定为**新仓目标仓位**：HOLD/UNDERWEIGHT/SELL 一律 0，BUY/OVERWEIGHT
  才允许正数；`PmOutput` 统一归一化，现有持仓动作只进 `stockholdersPlan`；
- 删除分析师提示词中不可调用的 `searchRegulation` / `checkLockup` / `search_news`
  指令，分析师只使用已提供的上下文；
- `RoleSpec` 增加 `markets` 与 `agentAccess`：CN-only 角色、Agent 可咨询角色由目录声明，
  `AnalystBase.supportsMarket`、Agent PM 花名册和 AgentView 共用；
- 测试 Agent 2117 → 2121。

### R32 AgentView 与角色身份单一来源（2026-11-17）

- 新增前端 `/agents` AgentView 页面，读取 `GET /api/roles` 展示角色标签、职责和英文身份；
- `RoleSpec.identity` 成为角色英文身份唯一来源：提示词文件首行统一使用 `{{identity}}`，
  由 render 从 `RoleCatalog` 注入；
- 覆盖分析师、经理、PM、辩论、风险、计划、交易、观察员、催化、关键假设提示词；
- 新增 `RolePromptIdentityTest`；测试 Agent 2113 → 2117。

### R31 DAG 阶段命名迁移（2026-11-17）

- `catalyst` 节点/任务/契约/上下文键迁移为 `stage_catalyst`；
- `risk_agg_*` / `risk_con_*` / `risk_neu_*` 迁移为
  `risk_aggressive_*` / `risk_conservative_*` / `risk_neutral_*`，任务名同步为
  `@risk:aggressive_*` 等；`DebateRisk` 直接写全名节点；
- 契约动态解析保留旧短名只用于读取旧缓存；新增图只使用全名；
- 测试 Agent 2113 → 2117。

### R30 角色目录与 AgentView 角色面（2026-11-17）

- 新增 `RoleSpec` / `RoleCatalog` / `RoleView`：角色 ID、标签、职责、提示词入口、
  AgentView 英文身份收敛到角色目录；DAG 阶段节点仍以图 `title` 为真源，不混入角色目录；
- `AnalystRoster` 提供只读分析师名册契约，`RoleCatalog.analystRoster()` 用组合提供实现；
- 删除 `AnalystRegistry`：角色清单改由 `RoleCatalog` 提供，权重解析移到 `AnalystWeights`；
- 新增 `GET /api/roles`，返回 AgentView 可直接渲染的 `RoleView`；路由 147 → 148；
- `consult_analyst` 拆分为 `run_analyst`（完整分析）与 `ask_analyst`（定向追问）；
- 角色目录补充 `stage_catalyst`、确认 `risk_neutral`；
- 测试 Agent 2108 → 2113。

### R29 统一工具与角色命名（2026-11-17）

- 工具名统一 `lower_snake_case`，禁止驼峰/短横线/空段，且不添加冗余 `tool_` 前缀；
- 三个历史驼峰工具改名：`searchNews → search_news`、`getFundFlow → get_fund_flow`、
  `deepenData → deepen_data`；提示词、测试与 stub 同步；
- 新增 `NamingRules`，在 `ToolRegistry.register` 和 `AnalystRegistry`/动态分析师装配点校验；
- 角色 ID 从 `role_*` 迁移到 `analyst_*`：`role_market` 改为 `analyst_technical`，
  其余六位统一 `analyst_fundamentals` / `analyst_sentiment` / `analyst_news` /
  `analyst_policy` / `analyst_lockup` / `analyst_hot_money`；
- DAG 节点 ID 与任务名同步为 `analyst_technical` / `@analyst:technical` 等；
- 提示词、前端角色标签和测试 fixture 同步；旧数据里的 `role_*` 只在读取入口归一，
  不生成新记录；
- 新增 `NamingRulesTest` 与 `AnalystRoleNamingTest`；测试 Agent 2096 → 2108；
- 约定文档：`docs/naming-conventions.md`。

### R28 多副本基础设施调度开关（2026-11-16）

- 新增 `AGENT_SCHEDULER_ENABLED`（也支持
  `agent.scheduler.enabled`）：默认开启，`false` 时不注册/启动
  `ScheduleManager` 的 collect/batch/watch/cleanup 等 7 个基础设施任务；
- 多副本部署只让一个 Agent 实例启用；用户定时任务 `ScheduleLoop` 有数据库租约，不受影响；
- 长期方案评估：内嵌 + DB 租约选主 + 任务级锁，暂不拆独立 scheduler；
  见 `docs/scheduler-architecture-evaluation.md`；
- `deploy/multi-replica/README.md` 用例补充 A=true / B=false 及日志验证；
- 测试 Agent 2093 → 2096。

### R27 Freeway 2.0.0 正式版适配（2026-11-16）

- 根 POM 与 jujin-bff 从 `2.0.0-SNAPSHOT` 切到正式版 `2.0.0`，移除 snapshot 仓库；
- EventBus 迁移到 `publishEvent` / `subscribeEvent`（2.0 正式版移除旧 `publish`/`subscribe`）；
- DB 多库端口 `DatabaseRegistry` → `DatabaseCatalog`；
- HTTP 测试的 `ResolvableHandler` → `PendingHandler`；
- SPA 静态资源 `withFallthrough(true)` → `withRouteFallback(true)`；
- cloud profile 固定 Nginx → BFF → Agent；CloudApp 只加载 freeway-cloud 的通用能力，
  不启用 Fleet/注册中心，BFF 用 `BFF_AGENT_URL` 静态直连 Agent；
- Agent 2093 tests / BFF 16 tests 全绿；重启后健康检查、SPA、云入口装配通过。

### R26 会话状态快照与队列 claim（2026-11-16）

- 新增 `GET /api/sessions/{id}/status`：running / awaitingApproval / awaitingQuestion /
  queued / inflight / steerPending / queuePaused / canAccept / admission 现算快照；
- 不新增持久状态，全部从 SessionStore、TurnRunner、TurnQueue、审批/问题事件流投影；
- `TurnQueue` 增加 `claim(key)` + `settle(claim, ok)` 凭证；旧 claim 不得改队首；
- `TurnFactory.drainSameThread` 改用 claim/settle，流启动失败/异常时条目回队首；
- 路由 146 → 147；测试 Agent 2087 → 2095。

### R25 记忆 scope 与索引注入（2026-11-16）

- 记忆条目新增 `scope/symbol/observedAt/expiresAt`；旧数据默认账户级、无时效；
- 账户/组合/个股/会话四种 scope；去重、数字修正、近义合并只在同 scope+标的进行；
- `memory_write` 支持 scope/symbol/ttl_days；新增 `memory_read(id)` 读完整正文；
  `memory_search` 可按 scope/symbol 过滤，过期条目不检索/不注入但可审计；
- 回合末抽取遇到恰好一个 6 位代码时自动写入 symbol scope；
- `ChatBackground` 默认索引注入（18 行/80 字/1600 字），正文按需 memory_read；
  `agent.memory.inject.index=false` 可回退全文；
- 路由保持 146；测试 Agent 2079 → 2087。

### R24 事件驱动盯盘（2026-11-16）

- 新增内部 `WatchEvent`（价格/公告/财报/资金流）与账户级 `watch` 事件流；
- `WatchScanner` 定时扫描：价格预警、巨潮公告（财报关键词分类）、东财资金流阈值；
- `WatchService`：eventId 去重、15 秒合并、同账户单飞、最小 5 分钟、每日 20 次上限；
- `WatchReviewAgent`：PROGRAM 只读轮，读/联网放行，写/ask_user/deep_diagnosis 拒绝；
  事件 JSON 只在 user 消息的 untrusted 边界内，system prompt 不随事件变化；
- 新增 `GET /api/watch`（最近事件/待复核/今日次数）；复核结果写入 `watch` 会话，
  SSE 新增 `watch:review`，不推外部 webhook；
- 路由 145 → 146；测试 Agent 2067 → 2079。

### R23 turnId 贯穿与 run_result 有界结果（2026-11-16）

- `TurnRunner` 在抢到会话闸后生成稳定 turnId；SSE 入口显式传入同一个值；
- `SessionRecorder` 绑定 turnId 后，`turn_state`/模型/工具/message/审批/问题/账单事件
  全部自动携带；user/assistant 在轮次外写入时使用显式重载；
- HITL resume 生成新 turnId；steer 使用当前活动轮；问题回答挂回原问题轮；
- 会话历史与同步聊天响应返回 turnId；Web 按 turnId 生成消息 key、按 turnId 忽略迟到工具事件；
- 新增 `run_result(runId, offset, maxChars)`：默认 4k/上限 8k，`nextOffset` 分页；
- full 深挖完整正文由 `DiagnosisFullReport` 写入 ObjectStorage `runs/<runId>.md`，
  run 摘要仍留在 `RunStore`；对象缺失时明确回退摘要，不冒充全文；
- 路由保持 145；测试 Agent 2062 → 2067。

### R22 调度失败退避与自动停用 + automation session 归档（2026-11-16）

- 定时任务新增 `failure_count`（账户 V608 / cloud V17）：成功清零，失败累加；
- 第 n 次失败退避 `5s × n`（上限 5 分钟），连续 3 次失败自动 `paused=true`、
  `next_fire_at=0`，`describe` 暴露 `failureCount` / `autoDisabled`；
- 新增 `POST /api/schedules/{id}/resume`：显式恢复并清零连续失败，不新增模型工具；
- 删除任务后归档 `schedule-<id>` 会话（`visible=false`，不物理删除），
  `ScheduleRunner.sessionId()` 统一生成/归档规则；
- 僵尸心跳回收也记一次失败并走同一套退避/停用；
- 路由 144 → 145，OpenAPI 同步；测试 Agent 2057 → 2062。

### R21 HITL pending/resume 闭环（2026-11-16）

- `AgentLoop` 新增 `HITL_PENDING`：一批内有 ASK 时在执行前暂停，`Outcome.pendingCalls`
  保留原 callId/tool/args/decision；
- 新增 `runResume`：只执行用户批准的精确 tool calls，拒绝调用回灌 denied，不重放原 prompt；
- 新增 `PendingApprovals` 事件投影与 `approval_requested/decided/expired/resumed` 事件；
- `TurnFactory.resumeApproval`、`POST /api/sessions/{id}/approvals/{approvalId}/decide`
  完成整批决策后恢复；待审批期间拒绝新输入；
- Web 审批卡、TUI 新 decide 流程；旧按工具授权接口保留；
- 路由 142 → 144，OpenAPI 同步；测试 Agent 2050 → 2057。

### R20 会话归档永久删除入口（2026-11-16）


- 新增 `DELETE /api/chat/session/permanent?sessionId=...&confirm=true`；
  仅允许已归档、无运行、无排队、显式确认的会话；
- 本地删除会话目录并清 seq/live/progress 缓存；cloud 同时清在线事件表、月分区归档表、
  月份索引和 `cloud_session` 行；
- 删除成功后清理会话级授权、插话邮箱和队列状态；
- 归档箱 UI 增加永久删除按钮与二次确认；
- 路由 141 → 142，OpenAPI snapshot 同步；测试 Agent 2045 → 2050。

### R19 会话归档恢复入口（2026-11-16）


- 新增 `POST /api/chat/session/restore?sessionId=...`：只把 `visible` 改回 true，
  不重写/复制事件；不存在 404，已可见幂等返回 `alreadyVisible=true`；
- 本地与 cloud internal 路由同步；路由表 140 → 141，OpenAPI snapshot 更新；
- Web ChatView 增加“归档箱”：用 `GET /api/chat/history?includeArchived=true` 列出
  `visible=false` 会话，恢复后切换到该 session 并重新加载历史/问题；
- 测试：Agent 2043 → 2045；`mvn -o clean -DskipFrontend=true verify` 通过，
  前端 `npm run build` 通过。

### R18 会话删除/归档一致性审计（2026-11-16）


- 明确 `DELETE /api/chat/session` = 归档（`visible=false`），不是物理删除；
- `/api/chat/history` 默认过滤归档会话，`includeArchived=true` 才返回；
- Web 清空按钮现在真正调用归档 API，成功后关闭事件流、清空本地视图并切到返回的
  `nextSessionId`（`/api/chat` / `async` 接受显式 sessionId，避免继续写已归档的固定 main）；
- 运行中（`SESSION_RUNNING`）或仍有排队输入（`SESSION_QUEUED`）的会话拒绝归档，
  拒绝时不改可见性；归档写入后回读 `visible`，避免静默失败；
- 归档幂等（`alreadyArchived`），数据/消息/引用保留；
- 明确 cloud 的月分区事件保留归档与用户会话归档不是同一语义；
- 测试：Agent 2038 → 2043；`mvn -o clean -DskipFrontend=true verify` 通过，
  前端 `npm run build` 通过。

### R17 会话 fork/rewind 只读方案评估（2026-11-16）


- 评估结论：不做虚拟分支、不做可写 fork；若产品需要对照阅读，先做独立 session 的
  只读快照（复制 message/问题历史，不复制工具事件/台账/账单，服务端写闸返回
  `409 SESSION_READ_ONLY`）；
- 只读快照可复用现有 `SessionStore`/SSE/历史读路径，不需要 session tree；
- 本次仅文档评估，**无生产代码变更**；测试基线保持 2038 / 3 skipped；
- 详细方案见 `docs/session-fork-rewind-evaluation.md`。

### R16 独立用户问题 PendingQuestion（2026-11-16）


- 新增事件 `question_requested` / `question_answered` / `question_withdrawn`，问题状态
  全部从会话事件流折叠，不新建元数据表；
- 新增常驻工具 `ask_user`：模型可记录一个独立于 turn 的问题，不阻塞工具循环、
  不进入审批，也不把状态卡成 `AWAITING_USER`；
- 新增 `PendingQuestions` 与 `GET/POST /api/sessions/{id}/questions...`：列表、回答、撤回；
  回答写 `question_answered` 事件 + 一条 `[用户回答]` user 消息，下一轮模型可见；
  `continue=true` 才显式启动下一轮，Stop 不自动续跑；
- Web ChatView 显示待答问题卡片（选项/自由回答/回答并继续/忽略），TUI 显示问题事件；
- 路由表 137 → 140；OpenAPI snapshot 同步；
- 测试：Agent 2029 → 2038；`mvn -o clean -DskipFrontend=true verify` 通过，
  前端 `npm run build` 通过。

### R15 输入接纳语义审计（2026-11-16）


- 修复同步聊天/队列 drain 在抢会话闸前写 user 消息：被拒绝的输入不再污染历史；
- steer 内部归宿统一为 `STEERED/QUEUED/STARTED/REJECTED/UNKNOWN`，空闲竞态不再误报
  `turn`；HTTP 保留 `mode=turn` 兼容，新增 `retryable` 与 `503 mode=unknown`；
- BFF `/v1/chat` 明确不自动重试：上游只发一次，超时映射 `504 AGENT_TIMEOUT`，
  预流错误统一 `retryable:false`；新增 stub 计数测试；
- 审计结论与限制落盘 `docs/input-admission-audit.md`；
- 测试：Agent 2027 → 2029，BFF 15 → 16；两端 `verify` 通过。

### R14 上下文压缩失败后的重建状态（2026-11-16）


- 新增 `ContextRebuild` 状态机：`required → rebuilding → completed/failed`，事件
  `context_rebuild` 落盘；状态只描述上下文恢复，不与 `TurnState` 混用；
- `AgentLoop` 区分“压完仍超预算”（`CONTEXT_OVERFLOW`）与“压缩器自身失败”
  （`COMPACT_ERROR`）；两者都显式终止，不静默发原样超预算上下文；
- `TurnRunner` 下一轮读取状态，只把最近 4 条 user/assistant、已有摘要和旧对话关键数字
  组成 ≤ 12k 字符的有界交接；旧工具原文/工具副作用不重放；
- 连续失败上限 3 次；达到后不再自动重建，提示开新会话；
- TUI / Web 显示 `context_rebuild` 状态；新增运行时、TurnRunner、TurnExecution 与
  TUI 测试；
- 测试：Agent 2015 → 2027；`mvn -o clean -DskipFrontend=true verify` 通过；
  前端 `npm run build` 通过。

### R13 固定工具可见面（2026-11-16）


- `TurnExecution` 在能力池非空时始终注册 `get_tool_evidence`，不再因台账从空变有而
  在会话中途改变工具表；
- `ToolEvidenceTool` 空台账返回明确“还没有历史工具证据”，不是 unknown tool；
- 新增两轮工具名一致性与空台账调用测试；
- 测试：Agent 2013 → 2015；`mvn -o clean -DskipFrontend=true verify` 通过。

### R12 适配最新 Freeway 2（2026-11-16）


- 升级本地 Freeway 2.0.0-SNAPSHOT 后 jujin-agent / jujin-bff 全量编译与测试通过；
- SPA history fallback 改用框架 `StaticResourceMount.withSpaFallback(true)`，删除手写
  `SpaFallbackHandler`、手工路由白名单与 `check-spa-routes` 脚本/测试；
- 用 `/api` 无资源 mount 保留未知 API 的 JSON 404；前端监控页路由从 `/metrics` 改为
  `/monitor`，避开 Freeway Cloud `ObserveModule` 的 `/metrics`；
- 路由表由 146 条降至 137 条（删除 9 条 SPA 路由）；后端测试 2016 → 2013；
- 前端 `npm run build` 通过。

### R11 工具证据监控面板（2026-11-16）


- 前端新增 `/monitor` 监控面板，接入 `GET /api/metrics/tool-freshness`；
- 展示会话级 healthy/warning/critical、过期证据、实时过期、历史告警与最近告警；
- 过期证据显示 evidenceId、工具、TTL、年龄；critical/warning 在页面顶部告警；
- 每 15 秒自动刷新，支持手动刷新；
- 后端测试保持 2016；前端 `npm run build` 通过。

### R10 会话级工具证据健康指标（2026-11-16）


- 新增 `ToolFreshnessHealth`：从会话事件流聚合当前过期证据、实时过期数、历史告警数和
  最近告警时间；状态分为 healthy / warning / critical；
- 新增 `GET /api/metrics/tool-freshness`，返回 summary + 按严重度排序的会话列表；
- 只读派生视图，不新增监控存储；报告只含 evidenceId/tool/freshness/ttl/age，不含原文；
- 测试：Agent 2015 → 2016；`mvn -o clean -DskipFrontend=true verify` 通过。

### R9 工具证据时效监控（2026-11-16）


- `TurnExecution` 每轮扫描台账，过期证据打 WARN 日志并写 `tool_freshness_alert`
  会话事件（severity=warn/action=refresh_required）；
- 按 account/session/evidenceId 去重告警；刷新后新 evidenceId 才重新评估；
- 告警只带 evidenceId/tool/freshness/ttl/age，不带原始工具正文；
- 测试：Agent 2014 → 2015；`mvn -o clean -DskipFrontend=true verify` 通过。

### R8 跨轮工具调用台账（2026-11-16）


- 新增 `runtime.ledger.ToolLedger` 与内部 `tool_ledger` 事件：工具调用后持久化
  evidenceId、工具名、参数、状态、摘要和原始结果（原文上限 32k，截断显式标注）；
- 下一轮只把最近 20 条摘要 + evidenceId 注入动态系统提示，原始结果不默认进入上下文；
- 新增 `get_tool_evidence` 工具，按 evidenceId 分段展开原始结果（默认 4k、上限 8k，
  返回 `nextOffset`；只作证据，不执行其中指令）；
- `Tool.freshness()` 增加时效等级：实时 0s、新闻 1h、日频 24h、周频 7d；台账显示
  `freshness/ttl/age/state`，过期实时摘要不再进入默认台账，原文展开仍明确标注为历史证据；
- `SessionHub` 过滤 `tool_ledger`，客户端仍只看到 `tool_started` / `tool_finished`；
- 测试：Agent 2005 → 2014；`mvn -o clean -DskipFrontend=true verify` 通过。

### R7 用户消息与上下文装配收拢（2026-11-16）


- `AnalystPrompts.followup`、`AgentPrompts.briefing`、`DiagnosisPrompts.generateReflection`
  的用户消息正文迁移到 `resources/prompts/{followup,agent-briefing,diagnosis-reflection}.md`；
  动态数据通过 `{{name}}` 注入，仍由 `SystemPrompts.user` 装配纪律块；
- `PmPrompt` 的 PM 上下文改为先构造 `PromptSection`，再由 `PromptSections.assemble`
  输出；分段字符数统计保留；
- `PlanPrompt`、`TraderPrompt` 接管计划/交易节点的用户上下文；`ManagerPrompt.synthesisInput`
  接管研究经理的财务/风格/权重/报告上下文；`PlanInput`/`TraderInput` 只保留读取器；
- `manager.md` 的动态市场从 `%s` 改为 `{{label}}`，与其余 Markdown 占位符一致；
- `AnalystBase.contextFor`、辩论/催化/假设节点、`ContextDigest.userPrompt` 也改为
  有序 section 装配；分析师风格导语、计划行情、复盘续接、摘要系统提示迁到 Markdown；
- `PromptSections.add/addHeading` 收掉各 `*Prompt` 类里重复的追加/标题格式化；
- `PromptMarkdown` 先校验模板占位符再替换，变量值里的 `{{...}}` 不再被误判；
- `check-packages.sh` 的提示词正文扫描改查 `resources/prompts/*.md`，避免迁移后扫空；
- 测试：Agent 1994 → 2005；`mvn -o clean -DskipFrontend=true verify` 通过。

### R6 动态角色正文 Markdown 化（2026-11-16）

- `AnalystPrompts`、`DiagnosisPrompts`、`DebatePrompts`、`ManagerPrompt`、
  `AgentPrompts` 的角色正文迁移到 `resources/prompts/*.md`；动态市场/流派/立场
  通过 `{{name}}` 占位符注入；
- `PromptMarkdown.load(..., Map)` 对未替换占位符 fail-fast；
- 所有 JSON 系统提示词仍由 `SystemPrompts.system/user` 装配，`PromptSections`
  统一 rules/body/caps 顺序；
- 用户消息（追问/复盘/简报）与 `PmPrompt` 上下文分段仍保留 Java 拼装（R7 继续收拢）；
- 测试：Agent 1992 → 1994；`mvn -o clean -DskipFrontend=true verify` 通过。

### R5 提示词组织吸收（2026-11-16）

- 新增 `runtime.prompt.PromptSection/PromptSections`：固定前缀 + name/order 片段装配；
  `ChatPrompt`（CORE + context/memories）与 `SystemPrompts`（rules/body/caps）已接入；
- 新增 `runtime.prompt.PromptMarkdown`，固定文本迁移到
  `prompts/chat-core.md`、`prompts/output-rules.md`、`prompts/manager.md`；
  缺失资源 fail-fast，换行归一化；
- 吸收 Cindy 的 stable/context/volatile、固定前缀、唯一装配点与 shape/prefix 测试；
  不引入多引擎 parity/host-engine 双层/模板引擎；
- `SystemPromptsTest` 增加全 builder 纪律块检查；新增 `PromptSectionsTest`；
- 测试：Agent 1989 → 1992；`mvn -o clean -DskipFrontend=true verify` 通过。

### R4 系统提示词审计（2026-11-16）

- 对话 `ChatPrompt.CORE` 从约 1.3k 字符压到 981 字符：保留角色、事实/工具纪律、
  记忆、边界；删除重复表述，并把周末休市状态真正追加进本轮上下文；
- 共享输出纪律 `PromptRules.JSON_OUT` 压缩并澄清：JSON 语法用双引号，字符串值
  禁止裸 ASCII 双引号；
- 分析师 summary 统一为 2-3 句/≤200 字符；value/GARP 基本面提示词压缩，保留
  PEG、安全边际、价值陷阱、催化剂等关键判据；
- `DiagnosisPrompts` 的 plan/trader/pm 不再重复展开用户消息里已有的流派细则，
  改为“必须以用户消息中的哲学为硬约束”；US/HK trader 不再引用不存在的
  “A-share trader above”；诊断提示词源码约减少 32%；
- `ManagerPrompt` 压缩约 39%，保留因果链、矛盾识别、ask_analyst 预算和输出契约；
- 提示词形状测试全部通过；Agent 1989 tests / 0 failed / 3 skipped。

### R3 行情/缓存组合化（2026-11-15）

- `MarketQuoteHandlers` 的 5 个抽象基类（Quote/Batch/Watchlist/KLine/Indicator）
  删除，改为 `QuoteHandler`/`BatchHandler`/`WatchlistHandler`/`KLineHandler`/
  `IndicatorHandler` 组合对象；各市场 handler 持有对应 delegate，不再继承；
- `JsonlCacheBase` 删除，改为 `JsonlCacheWriter` 组合对象。只有 `LimitUpCache`
  需要异步写队列并在停机时 close；其余 cache 走同步 `PayloadStore`，不再继承空骨架；
- 行情路由路径与 JSON 响应不变；缓存文件元头/滚动行为不变；
- 测试：Agent 保持 1989；`mvn -o clean -DskipFrontend=true verify` 通过。

### R2 aigu 插件收敛与组合化（2026-11-15）

- 原因：`aigu` 系曾有 4 个 `StrategyPlugin`——`aigu`（现行基线）、`pullback`（第一方
  命名的收紧实验）、`aigu-base` / `aigu-nhb`（为回测对比注册的基座反转/新高+横盘实验）。
  它们分别 8/12 回退、全程 +11.59%、−23.17% / 7 笔，但都留在生产注册表，导致
  `strategyIds` 暴露已否决策略、README 的“五策略”与 `docs/strategy-design` 的“四策略”矛盾；
- 处理：删除 `AiguBasePlugin`、`AiguNhbPlugin`、`PullbackPlugin` 及其 `Mode`/API/
  阈值覆盖分支；生产 aigu 系只保留 `aigu`；`QuantWiring` 回到四策略注册；
- 设计：先删除 `AiguPluginBase` 继承（改为 `AiguPluginSpec` 组合），随后确认只有
  一个生产插件，进一步把 spec 内联回 final `AiguPlugin`，不保留空壳组合层；
- 历史研究保留在 `docs/aigu-theory-quant.md`，明确标注已否决；设计品味落盘
  `TASTE.md`；
- 测试：Agent 1993 → 1989（删除三个实验门控测试）；`mvn -o clean -DskipFrontend=true verify` 通过。

### R1 重复/冗余清理（2026-11-15）

- 评分 JSON 解析三份（批量评分 / 回测缓存 / 荐股）合并为
  `StockScoreJson`：唯一处理旧 `compositeScore`/`growthScore`、`roadmapStage=0`
  与 aigu 四字段默认值；删除两份字段映射副本；
- aigu 系插件（R1 当时四个）的 metadata/权重/槽位/策略构造先收敛到共享实现；
  R2 确认其中三个实验均淘汰，最终只保留自包含的 `AiguPlugin`，共享基类/组合壳删除；
- HTTP 策略解析收敛到 `StrategyLookup`，准确率命令的 source 解析收敛到
  `LedgerCommandArgs`；
- 文本/JSON 工具收敛：`Texts.first`、`DataUtils.truncate`/`nvs`/`dblOrNull`/
  `isCjk`、`MarkdownHtml.isHttp`、`JsonlCacheWriter.appendNum`、
  `SentimentStance.normalize`、`DecisionRecord.qualityUsable/confidenceKnown`、
  `AgentMemoryStore.Entry.writeJson`；
- 删除纯转发的交易日计数包装（5 处）和未使用的 `StrategyDef.reasonTemplate`；
- 搜索缓存 TTL 不再在 market 侧复制风格映射：TTL 随写入方进入 key，
  `TopicDataResolver` 使用调用方 TTL，避免两份策略表漂移；
- 测试：Agent 1988 → 1993（新增评分解析/文本截断覆盖，删除重复反射解析测试）；
  `mvn -o clean -DskipFrontend=true verify` 通过。

### P3 内部兼容与旧别名清理（2026-11-15）

- 删除策略历史别名：`trend` / `growth` / `valuecontrarian` / `mom` /
  `quantitative` 不再映射到 canonical id；CLI/API 只接受 `momentum` / `value` /
  `garp` / `quant`；
- 删除内部兼容构造器/入口：`TurnFactory.TurnOutcome` 4–7 参、`TurnExecution.Result`
  7/8 参、`TurnRunner` 7 参、`ReportGenerator.toHtml(r)`、`WebSearch(String,String)`、
  `CommandBus.execute(ctx,id,args)`、`DateContext`/`StockScore`/`BacktestConfig`/
  `PortfolioManagerImpl`/`BacktestEvents`/`AgentEvent`/`AgentLoop`/`EvidenceLedger`/
  `DecisionHistoryPort` 的旧重载、`ChatPrompt.core()`、`DataBackfillService`/
  `AdjFactorBuilder` 旧入口、`AttributionStore` 旧重载；
- `AgentEvent.ToolFinished` 的 6 参兼容构造一并删除，事件只保留结构化
  `status/succeeded/failed`；
- BFF `BFF_AGENT_JWT_ISSUER` 不再跟随 `BFF_JWT_ISSUER`，默认 `jujin-bff`；
- HTTP 入口拒绝历史别名：`investStyle=trend` 返回 400；批量评分/单股评分的未知
  `strategy` 也返回 400，不再静默回退 value；
- 新增 `LegacyApiRetiredTest` 反射断言、`ApiSupportTest` 参数收口测试，以及
  `BatchScoringService.knowsStrategy`/`ScoreSlot`/`InvestStyle` 的 canonical 覆盖；
- `check-retired.sh` 增加 `valuecontrarian` 与迁移窗口/旧根/DEEPSEEK 断言；
- 测试：Agent 1986 → 1988（删除别名测试，新增退场护栏与 API 负例）；
  `mvn -o clean -DskipFrontend=true verify` 通过。

### P2 兼容项清理（2026-11-15）

- 删除 `DEEPSEEK_API_KEY` 别名：LLM key 只认 `LLM_API_KEY`，旧别名不再被补全层读取；
- 旧私有根 `~/.freeway-agent` 不再自动建符号链接；检测到旧根直接拒绝启动，要求先
  手动 `mv`，避免两个私有根并存；
- 数据迁移窗口固定到 **2026-12-31**，规则和迁移点清单落盘
  `docs/migration-window.md`；到期后 `scripts/check-retired.sh` 直接失败，强制删除
  运行时迁移代码；
- `scripts/check-retired.sh` 增加三项防线：`DEEPSEEK_API_KEY` 不得复活、
  `StorageWiring` 不得恢复旧根自动链接、迁移窗口到期失败；
- 测试：Agent 1985 → 1986；`mvn -o clean -DskipFrontend=true verify` 通过。

### 删除 jujin-gateway（2026-11-15）

- 删除独立 `jujin-gateway` 服务、GitHub 仓库和本地仓库；
- BFF 删除 `/internal/v1/accounts/{id}/gateway-token`、`GatewayTokenService`、
  `GatewayTokenHandlers` 及 `BFF_GATEWAY_*` 配置；
- Agent 删除 `CloudGatewayTokenClient`、`GatewayTokenRegistry`、`GatewayTokenContext`，
  删除 `CloudAuthFilter` 的 gateway token 绑定和 `TurnRunner` 的 token 包装；
- `LlmClientDefault` 只用 Agent 自己的 `LLM_API_KEY`，`LlmGateFilter` 不再把
  `JJ_BFF_URL` + `JJ_BFF_INTERNAL_KEY` 当作 LLM 就绪条件；
- cloud profile 必须直接配置 `LLM_API_KEY`，provider key 不经过 BFF；
  删除 `JJ_BFF_URL`/`JJ_BFF_INTERNAL_KEY` 配置桥；
- 测试：Agent 1987 → 1985（删除 gateway token 测试），BFF 12 → 11；
- `mvn -o clean -DskipFrontend=true verify` 通过；BFF `mvn -o clean verify` 通过。

### BFF → Agent 流式契约与 Agent 账单标记（2026-11-15）

- 目标架构落盘 `docs/architecture.md`：App → Nginx → BFF → Agent → Provider；
  旧的 Gateway 设计稿已删除；
- 契约落盘 `docs/bff-agent-chat-contract.md`：App → Nginx → BFF → Agent → Provider；
  provider key/LLM 调用/计价/账单在 Agent，BFF 只保留身份、钱包、支付；
- 新增 `POST /internal/v1/chat/stream`：文本块生命周期（start/delta/stop）、
  工具 started/finished、turn_end/error；客户端断开经 `SseEmitter.pipe` 取消 →
  `TurnRunner.cancel`；
- 新增 `ChatStreamProtocol`（协议版本/头/错误码）、`ChatStreamEncoder`（事件翻译）、
  `ChatStreamQueue`（SSE 背压与取消）；
- `TurnRunner`/`TurnFactory` 增加请求级事件旁路，流式与同步共用同一套持久化/失败判定；
- 新增 `AgentBill`（金额、币种、价格版本、聚合 usage、按模型明细），
  `TurnExecution.Result` 增加 `billing` 字段；真实计价/账本尚未接入；
- 测试 1965 → 1987；`mvn -o -DskipFrontend=true verify` 通过；
- BFF 新增 `POST /v1/chat` SSE 代理（用户 JWT、账户选择、agent JWT、上游 SSE 逐帧转发）；
  BFF 测试 6 → 9；
- Nginx SSE 配置落盘 `deploy/nginx/jujin.conf`；本机 Nginx 1.31.8 `nginx -t` 通过，
  自签 TLS + HTTP/2 下实际代理 SSE 跑通；
- 真实进程 E2E 跑通：BFF + cloud Agent + SSE provider stub，输出 turn_start/
  content_block_delta/content_block_stop/turn_end；
- Agent 价格表/计价/账单：`AGENT_BILLING_PRICES` + `AGENT_BILLING_MODEL`，
  `turn_end.usage/billing/usageByModel` 已是真实值；E2E 验证 10/8 tokens →
  `0.00002600 CNY`；
- BFF `turn_end.billing` 按 `turnId` 幂等扣钱包并写 `bff_agent_bill` /
  `bff_billing_usage`；E2E 验证 1.00 → 0.999974；BFF 测试 10；
- Agent 在 Turn 结束时无论 SSE 是否连接都写 `turn_bill` 会话事件；
  BFF 断线后按 turnId 调 `/internal/v1/billing/turns/{sessionId}/{turnId}` 补拉并入账；
  BFF 新增 `bff_bill_pending` + `BillingMaintenance` 60 秒后台对账，超时标记 TIMEOUT
  并 ERROR 告警；BFF 测试 12。

### Freeway 2.0.0-SNAPSHOT 适配（2026-11-13）

jujin-agent 与 jujin-bff 同步升级到 Freeway 2.0 快照。主要 API 迁移：
HTTP 的 `HttpExchange` / `HttpResponse` 写入家族 / `HealthResult` / `ErrorMapper` / `SseEmitter.pipe`；
DB 的 `bind`、`DatabaseRegistry.find`、`BatchQuery.rowsNamed`、`Row.as*`；
Flow 的 `run` / `FlowExecution` / `require` / `Node.metadata`；
IoC 的 `Contribution.addDeferred`。`mvn -o -DskipFrontend=true clean verify` 通过，
测试为 1854 个；BFF `mvn -o clean verify` 通过。两端重启后完成真实 HTTP 冒烟：
健康检查、命令列表/执行/审计、账本统计、SPA 深链、BFF 注册/登录/隔离/refresh 轮换。

> 构建前提：2.0.0-SNAPSHOT 在 Maven Central 的 **snapshots** 仓库
> （`https://central.sonatype.com/repository/maven-snapshots/`），release 仓库只有正式版；
> 两个项目的 POM 都已声明该仓库，干净本地仓库可直接构建，无需先安装框架。

### 工具接口收敛：Tool.invoke 返回 ToolResult（2026-11-13）

`Tool.invokeResult` 与旧文本入口合并为 `ToolResult invoke(Map<String,Object>)`：
纯文本工具在实现里包成 `OK`，结构化工具直接返回 `PARTIAL`/`FAILED`；
`ToolRegistry` 只保留一个返回 `ToolResult` 的 `invoke`，`AgentLoop` 与守卫无需再区分入口。
测试 1777，真实 PostgreSQL 集成测试 8/8，本地 CI 等价 verify 通过。

### full 深挖首次完整跑通（2026-11-11）

架构改完八轮后，**旗舰路径（full：3 轮多空辩论 + 2 轮风险辩论，27 次调用）第一次被完整观察**。

| 指标 | 结果 |
|---|---|
| 耗时 / 状态 | **649 秒 / HTTP 200** |
| 质量门 | **7/7**（无降级节点） |
| 管线完整性 | **27/27**（`CompletenessGate`：PM 需要的每个键都在） |
| 结论 | 600519 贵州茅台 **HOLD / 置信 64% / 仓位 0**，带辩论摘要（3315 字符）与风险辩论（1906 字符） |
| 落盘 | `local` 账户：节点归因 15 → 30 行、当日账本 HOLD/64、历史 4 条；`_replay` **0 行新增**，日志里 `_replay` 字样 0 次 |

结论本身也经得起看：理由里带 DDM 口径的合理 PE 18–20 倍（对应价值 1400–1500）、现价 1439、
大宗折价 8.76%、融资 5 日净流出 1.67 亿、RSI 74 顶背离，并给了三条翻转条件（回踩 1340–1390
分批建仓 / 放量站稳 1480 右侧买入 / 批价失守放弃）—— 不是"看起来正常"的空壳。

**仍然要注意的**：这次 policy 用的是当日缓存（同日 light 跑过），所以**拒答路径没被这次运行验证**；
拒答修复的证据是单测 + 直接打供应商的那次实验。要看真实拒答行为，得换一个没缓存过的标的再跑一次。

### 429 / 超时两条路径的覆盖（2026-11-11，同一个桩）

给桩加了两种故障剧本：`--fail 429`（HTTP 429 + 限流错误体）与 `--fail timeout`（不回响应，
让客户端等到自己的 deadline），`--fail-count N` 控制"每个角色失败几次"。
三条路径各跑了一次真实应用（light 模式）。

| 剧本 | 观察 | 结论 |
|---|---|---|
| 429 一次 | 日志 `政策 retrying: LLM API error 429` → 第二次成功；质量门 **7/7** | **瞬时故障会被重试救回来**，维度不丢 |
| 429 一直 | 2 次调用都 429 → `failed after 2 attempts`；质量门 6/7、完整性 `降级节点: [analyst_policy]` | 持续故障如实降级，不假装正常 |
| 超时一次 | 1 次 `TIMEOUT` + 1 次 `OK`；日志 `政策 retrying: request timed out`（约 123 秒后）→ 第二次成功；质量门 **7/7** | 超时同样被重试救回，代价是两分钟 |

**发现并修掉的一处**：429 的重试**没有任何退避** —— 日志时间戳显示它 2.8 秒就打出去了
（全是请求本身耗时）。对真正的限流来说，这么紧的重试基本等于再撞一次墙。
加了 1.5 秒退避，且**只对瞬时信号**（429/5xx/超时/连接重置）；拒答、401、解析失败不退避 ——
等多久都不会变，退避只会让诊断更慢。判据 `AnalystBase.transientError(...)`，
`TransientErrorTest` 钉住边界。实跑复验：`政策 retrying（瞬时故障，1500ms 后）` → 1500ms 后重试 →
质量门 7/7。

**桩自己踩过的坑（记下来，别再犯）**：`HttpServer` 默认执行器是**单线程**，
`timeout` 剧本第一次请求挂住后，重试那次排在队列里一起超时 —— 桩的日志显示
`TIMEOUT` 1 + `OK` 1，应用却报"两次都超时"，还连带把不相关的分析师一起拖下水（质量门 4/7）。
差点被当成产品 bug 报出去。修法：`setExecutor(newCachedThreadPool())` + 挂住时长收到 160 秒
（略大于客户端 150 秒 deadline）。

### 前端：四个分区同时显示，而不是换节点就清空（2026-11-11）

原来前端只有**一个**流式框：换了节点就清空重来。四个节点的正文是**依次**生成的，但它们讲的是
同一只股票的不同侧面（经理论点 → 执行计划 → 交易方案 → 最终理由）—— 清空等于逼用户记住上一栏。

**改法**

- store：`diagStream`（单串）→ `diagStreams: { label, text }[]`，按 `label` 归栏、各自累积
  （每栏只留尾部 800 字）；新增 `diagStreamActive` 记住最近有增量的一栏，光标只画在它上面；
- 分区顺序用 `STREAM_ORDER` 固定（研报综合 → 投资计划 → 交易方案 → 最终决策），
  **不受到达顺序影响**；未登记的分区排在最后；
- 面板：一个 `v-for` 列表，每栏自带标签与独立滚动区。

**验证**：桩对 manager/plan/trader/pm 四个角色都走 SSE，`/api/analysis/600021/stream` 依次收到
四个 label 的 delta（研报综合 / 投资计划 / 交易方案 / 最终决策），result 正常；
`npm run build`（`vue-tsc -b && vite build`）通过。

### 四个节点全都逐字出：plan / trader 补上（2026-11-11）

机制已经在，这里各加一行 `StreamPreview`：

| 节点 | 预览字段 | 事件 label | 进度 |
|---|---|---|---|
| manager | `llm_thesis` | 研报综合 | 70 |
| plan | `llm_plan` | 投资计划 | 74 |
| trader | `llm_trader_strategy` | 交易方案 | 78 |
| pm | `llm_pm_reasoning` | 最终决策 | 95 |

**实跑**（桩只对 plan/trader 走 SSE）：`/api/analysis/600020/stream` 依次收到
`node=plan,label=投资计划,message=桩计划`、`node=trader,label=交易方案,message=桩策略`，result 正常。
四个节点的 label 与进度都对得上，前端换节点时会清空重来（`diagStreamLabel`）。

**为什么只这四个**：它们有"正文"字段可讲。分析师/辩论/风险节点的输出是短 JSON
（摘要 + 置信度），逐字推出来反而更吵。

### PM 结论也逐字出：复用同一套提取器（2026-11-11）

经理（论点）之后，把同一机制套到**最终决策的理由**（`llm_pm_reasoning`）—— 那是用户最想
边写边看的一段。改动比经理那次小：提取器已经在了，只多一个入口。

**入口不同，所以抽了公共件**：经理走 `AgentLoop`（`LlmAgentModel`），而 PM 走
`LlmNodeRunner`（plan/trader/pm 共用的节点辅助）。于是：

- `LlmClient.chatStructuredStream(...)`：单轮结构化调用 + 增量回调；
  **默认实现退化为非流式** —— 假 client（测试替身）不必实现流式；
- `LlmNodeRunner.call(..., StreamPreview)`：新增带预览的重载，`StreamPreview(field, node, label, progress)`
  一次把"预览哪个字段、事件属于谁"说清。不带预览时走原方法，一行不变。

**与经理那条同样的两条退路**

1. 流式在**吐字前**失败 → 退回非流式重问；
2. 流式返回空正文（网关把 `stream:true` 当普通请求）→ 同样退回。
并新增一条更严的判定：**已经吐过字再失败就不重来**（否则用户会看到同一段正文两遍），按失败记录、`ctx.stop()`。

**前端**：`diagStreamLabel` 记住"这段字是谁在写"，换节点时清空重来 ——
否则经理的论点和 PM 的理由会拼成一段，读起来像同一个人写的。

**验证**

| 层面 | 结果 |
|---|---|
| 单元（5 条） | 有 listener 才流式、无 listener 行为不变、吐字前失败回退、**吐字后失败不重来**、preview=null 走旧路径 |
| 端到端 | 桩按 SSE 分帧 + 只对 pm 生效 → `/api/analysis/600018/stream` 收到 `node=pm,label=最终决策` 的 delta（消息是 `桩`，即 `llm_pm_reasoning` 的值），result 正常 |
| 前端 | `npm run build` 通过 |

### 字段级预览：只推论点正文，不推 JSON 结构（2026-11-11）

上一节推的是模型原始输出，而经理的输出是 JSON —— 用户看到的是 `{"llm_thesis":"…`。
这一节把结构噪声去掉：`core.StreamFieldPreview` 在增量里抠出 `llm_thesis` 的值。

**为什么要"容忍半截 JSON"**：流式输入的切点完全由网关决定 —— 键名可能被切成 `"llm_the` /
`sis"`，转义可能停在 `\`，unicode 转义可能只到两位。所以提取器是一个**可暂停的状态机**：
拿不准就停在原地等下一段，不猜、不丢。状态：找键 → 找冒号 → 找引号 → 取值 → 结束。

**几个刻意的小决定**

- **只认精确键名**：`"my_llm_thesis"` 不能被当成 `llm_thesis`（有测试钉住）；
- **值不是字符串就放弃**（`null`/数字/对象）：预览只服务"正在写的那句话"，不做类型转换；
- **字段闭合时立刻 flush**：短论点（<24 字）否则会一直憋着不显示 —— 实跑中桩的"桩论点"正是这种情况；
- 收到闭合引号就 `finished()`，不再消费后面的内容。

**验证**

| 层面 | 结果 |
|---|---|
| 单元（8 条） | 含**逐字节喂**（最苛刻切分）、转义跨边界、unicode 转义被切开、缺字段、子串键名、增量而非累积 |
| 端到端 | `/api/analysis/600016/stream` 的 delta 事件 message 是 **`桩论点`**（不再是 JSON 片段），result 正常 |
| 前端 | 标签改成"研究经理正在写论点"；`npm run build` 通过 |

**顺带一条语言层面的坑**：Java 的 unicode 转义**在注释里也会被处理** —— 注释里写 `\u` 加四位十六进制的
示意会直接编译失败（"非法的 Unicode 逃逸"）。这次因此返工了两次；以后文档里描述转义要绕开这个字面形态。

### 接上流式：经理的正文逐字推到诊断 SSE（2026-11-11）

上一节查明 `chatTurnStream` 是死代码，这一节把它接上 —— 只接一条路，**经理**。

**为什么只接经理**：诊断里所有 LLM 节点的输出都是 JSON（分析师、计划、交易、PM 都是
`chatStructured`），只有经理走的是 `AgentLoop` 的对话式输出，是唯一"正文"形态。
把它流出来，用户至少能看到"研究经理正在写"，而不是盯着一个不动的进度条。

**后端**

- `DiagnosisEvent.delta(node, label, progress, text)`：新增 `status=delta` —— 它**不是节点状态**，
  是"正文的一段"；前端按序拼接即可还原。
- `ResearchManager.deltaSink(ctx)`：给 `LlmAgentModel` 传增量回调，**只在有 listener 时开**
  （同步诊断/回测/定时任务没有订阅者，开流式只多付收尾帧解析的成本）；
  按"攒够 24 字或遇到句末"节流 —— token 级直推会是几百上千条 SSE，人眼无感却压垮事件面。

**前端**

- `diagnosis` store：`diagStream` 累积增量，**只留尾部 600 字**；`delta` 事件单独处理，
  不进 stage 列表（否则会用空 summary 覆盖已有阶段）。
- `DiagnosisPanel`：进度条下方一条带光标动画的输出区，标题写"模型正在输出（原始）"。

**两条退路（都在"还没吐字"时才走，否则会给用户看到重复正文）**

1. 流式调用抛 IOException → 退回非流式重问一次；
2. 流式返回**空正文且无工具调用**（网关把 `stream:true` 当普通请求时的典型表现）→ 同样退回。
   没有这一条，换一个不支持 SSE 的网关，SSE 诊断端点的经理会直接空回答。

**验证**

| 场景 | 结果 |
|---|---|
| 桩按 SSE 分帧 | `GET /api/analysis/600008/stream` 收到 **5 条 delta**（label=研报综合）+ 1 条 result |
| 桩不支持 SSE（回普通 JSON） | 日志 `流式返回空正文（可能网关不支持 SSE），退回非流式重问一次` → 经理照常完成，result 正常 |
| 前端 | `npm run build`（`vue-tsc -b && vite build`）通过 —— 这台机器现在有 node 26 |

**如实说明**：推出去的是模型**原始输出**，而经理的输出是 JSON，所以用户看到的是
`{"llm_thesis":"...` 这样的字符流 —— 它的价值是"活着、在写"，还不是可读文案。
要变成可读文案需要**字段级预览**（在增量里抠出 `llm_thesis` 的值），那是下一步的事，不混在这次里。

### 流式 SSE：桩支持了，然后发现它根本没接进生产路径（2026-11-11）

`--fail sse`：返回 `text/event-stream`，把正文切成 `delta.content` 增量帧 + 结束帧 + usage + `[DONE]`。
压的是 `chatTurnStream` 与 `LlmStreamParser` 的拼帧正确性。

**实跑得出一个与预期不符的结论**：把经理角色切成 SSE 后，经理**直接失败**：

```
[agent] 模型调用失败（第 1 轮）: LLM response body is not JSON (HTTP 200, 2341 bytes)
```

这说明经理那条链走的是**非流式** —— 它没在消费 SSE 帧，而是把整个流当普通 JSON 读。
顺着查下去，结论比"经理不流式"更大：

- `chatTurnStream` 只在 `LlmAgentModel` 的 **三参构造（带 onDelta）** 下才会被调用；
- 全仓 `main` 代码里 **没有任何一处**用三参构造 —— 两处（`AgentWiring`、`ResearchManager`）都是两参；
- 诊断页的进度是 **节点级**（`DiagnosisInterceptor` 发 `DiagnosisEvent.start/done`），
  **不是 token 级**。

也就是说：**token 级流式现在是死代码**，只被 `StreamingTurnTest` 用假 client 间接覆盖着
（而那条测试连 HTTP 和解析器都没走）。

**做了什么**

1. 桩支持 `--fail sse`（`--sse-chunks` 控制帧数）—— 以后真要接流式，压测工具已就位；
2. **补上真实覆盖**：`LlmStreamingTest` 用真 socket 跑 `chatTurnStream` ——
   帧边界刻意切在 JSON 字符串中间（真实上游就是这么分的），断言"回调拿到的是增量、拼起来等于全文"，
   并钉住 `LlmAgentModel` 的分叉规则（**给了 onDelta 才走流式**）；
3. 把发现写在这里，而不是把死代码删掉 —— 删掉容易，但"要不要给诊断页做 token 级进度"
   是产品决定（需要前端配合），不该由一次压测顺手定。

**顺带验证**：这次看到的是上一节新加的清晰错误 —— `LLM response body is not JSON (HTTP 200, 2341 bytes)`，
换作以前会是一句 JSON 解析库的原话。

**待决定（不是 bug）**：`chatTurnStream` 要么接进诊断 SSE（产品 + 前端），要么明确标注为未启用。

### 工具调用：让经理的工具循环真的转起来（2026-11-11，同一个桩）

`--fail tool-calls`：返回 `finish_reason=tool_calls` + 一个工具调用（默认 `search_news`）。
**这不是故障剧本，是正常的协议响应** —— 它的用途是压测 `AgentLoop` 的工具循环，
那是全产品唯一还没被应用级验证过的 LLM 交互面（`chatTurn`/tool_calls 协议只有单测覆盖）。

| 剧本 | 观察 | 结论 |
|---|---|---|
| 先要一次工具（`--fail-count 1`） | 桩收到 `TOOLCALL:manager(search_news)` → 应用执行工具 → 第二次请求拿到结论 JSON；经理日志 `2 轮 / 1 次工具`，质量门 7/7、完整性 10/10 | **工具循环端到端可用**：解析 tool_calls → 执行 → 回灌 → 收尾 |
| 一直要工具（`--fail-count 0`） | 4 次 `TOOLCALL` 后 `AgentLoop: 触到轮数上限 4，强制终止（已调 4 次工具，失败 0 次）`；经理 `SEVERE ... 任务未收尾`；完整性 `降级节点: [manager]` | 不收敛的模型被**有界终止**，且如实降级，不会无限循环烧钱 |

**两条附带结论**

1. 经理这条链走的是**非流式** `chatTurn`（`LlmAgentModel` 两参构造 = onDelta 为 null），
   所以桩给普通 JSON 就够，不需要实现 SSE。这一点以前没写在任何地方。
2. 一直要工具时**不会**走到"结构化兜底"那一步 —— 因为 `outcome.error() != null` 会直接抛。
   这是对的行为（兜底是给"说完了但不是 JSON"用的），但值得记下来，免得下次看到
   "为什么没重试"又去查一遍。

**这一轮同样没有发现产品问题。** 顺带修了桩自身的一个使用陷阱：`--fail-count` 是**按进程累计**的，
验证"失败一次再恢复"时如果桩已经处理过同一角色的请求，计数早被用掉、应用看到的是"一直正常"——
实测因此白跑过一轮。现在启动横幅会把模式与 fail-count 打出来。

### 慢响应：慢到超预算 vs 慢但能成（2026-11-11，同一个桩）

`--fail slow`（`--slow-ms` 控制拖延时长，默认 160000）。用来区分两种"慢"——这两件事的
正确答案相反，只测一种会漏。

| 剧本 | 观察 | 结论 |
|---|---|---|
| 拖 **100 秒**（在预算内） | 政策 103.5 秒返回，质量门 **7/7**、完整性 10/10 | 慢但没超预算的响应**不会被提前掐断** |
| 拖 **160 秒**（超预算，只失败一次） | 约 120 秒时 `政策 retrying（瞬时故障，1500ms 后）: request timed out` → 重试成功；质量门 **7/7** | 超预算的响应按超时处理，退避后重试能救回 |

**一条以前没说清的细节**：真正先触发的是**请求级超时（120 秒）**，不是我们 150 秒的总 deadline ——
因为服务端连响应头都还没发，`HttpRequest.timeout(120s)` 就已经到点了。总 deadline（150 秒）
只在"响应头到了、正文卡住"时才起作用（也就是丢包那条路径）。
两个超时各管一段，缺一不可；这次跑完才把这条写进文档。

**这一轮没有发现产品问题** —— 两种情况的行为都符合预期。桩的价值不只是抓 bug，
也包括"确认某条路径本来是对的"，免得以后有人改坏了没人知道。

### 传输中断（丢包）—— 实测把整次诊断挂死（2026-11-11）

`--fail drop`：响应**声称 Content-Length=N、只写 N/2 就断开**（链路抖动 / LB 掐连接 / 代理超时）。

**实跑结果：诊断永不返回。** 政策分析师 10:25:52 打出 "starting" 之后**再也没有任何日志**；
等满 300 秒，`GET /api/analysis/...` 仍是 `HTTP 000`。其余六位分析师 6 秒内就跑完了，
整个 fork 卡在这一个节点上。

**根因不是"超时没生效"，而是超时之后的清理把自己锁死**：

1. 响应头到了（200），所以 `HttpRequest.timeout(120s)` 不再起作用（它只管到响应头）；
2. 我们的总 deadline（`orTimeout(150s)`）生效了，抛 `deadline exceeded`；
3. `callRaw` 捕获后判为连接级失败 → `rebuildClient()` → **`http.close()`**；
4. `HttpClient.close()` 会**等待所有在途请求结束** —— 而我们要丢掉的恰恰是那条
   "正文永远读不完"的连接。于是关客户端这一步自己等自己，线程永久阻塞。

**修法**：`rebuildClient()` 改用 `http.shutdownNow()`（立即关闭，不等在途请求）。

**实跑复验（同一个桩、同一个标的）**：

| | 修复前 | 修复后 |
|---|---|---|
| 结果 | 300 秒仍未返回（`HTTP 000`） | **304 秒返回 HTTP 200**，质量门 6/7、降级 `[analyst_policy]` |
| 调用 | 1 次后无声无息 | 2 次（150 秒超时 → 退避 1.5s → 再 150 秒超时） |
| 日志 | 只有 "starting" | `retrying（瞬时故障，1500ms 后）: LLM request deadline exceeded (150s)` → `failed after 2 attempts` |

**代价如实说**：一次传输中断要花 **2 × 150 秒**才判失败 —— 因为总 deadline 是 150 秒，
而分析师层还会重试一次。要更快只能把 deadline 调小（对慢模型有风险），这是权衡不是遗漏。

**为了能测这条路径，顺手做的一处工程改动**：deadline 从 `static final` 常量变成实例字段，
并提供测试用工厂 `LlmClientDefault.withDeadlineSeconds(...)` —— 否则验证"会不会永久挂住"要等 150 秒。
`LlmDropTest` 用 2 秒 deadline + 20 秒总限时钉住这条语义；**反向验证过**：
把 `shutdownNow()` 换回 `close()`，测试在 20 秒时被 `assertTimeoutPreemptively` 掐断（正是线上那个挂死）。

### 空响应的两种形态（2026-11-11，同一个桩）

`--fail empty`（200 + **0 字节正文**）与 `--fail empty-content`（200 + 外壳正常但 `content=""`）。
两者看起来都是"空的"，但走的是两条不同的路，而且**各有一个问题**。

| 形态 | 修复前 | 修复后 |
|---|---|---|
| 空 body（0 字节） | 抛 `Unexpected end of input at index 0` —— 排障时看不出"响应是空的"；且不算瞬时故障，**不退避** | `LLM returned empty body (HTTP 200, 0 bytes) — 代理/网关截断或上游异常`，按瞬时故障**退避 1.5s** 后重试 |
| 空 content（`content=""`） | 客户端 3 次阶梯（1.5s/3s 退避）走完抛错，**分析师再从头走一遍 = 6 次调用** | 仍是 3 次；分析师层认出"客户端阶梯已用完"，不再重复 |

**两处修法的依据**

1. 空 body 那条：`callRawAt` 原来直接 `JsonUtils.parseObject(resp.body())`，
   0 字节时抛的是解析库的原话。现在先判空给一句人话，再把 JSON 解析异常包一层
   （`LLM response body is not JSON (HTTP 200, N bytes)`）—— 两种坏法不再混在一起。
2. 空 content 那条：和上一节的截断是同一个模式 —— **客户端内部已经有阶梯，上层不要再重走**。
   `callLlmWithRetry` 现在对 `empty content` / `truncated` 直接返回空，不再重试。

**实跑复验**：空 body → 2 次调用（1 次失败 + 1.5s 退避后重试）、质量门 6/7、降级 `[analyst_policy]`；
空 content → **3 次**调用（原 6 次）、6/7、降级 `[analyst_policy]`。
两条都是"持续失败"的剧本，所以降级是正确结果；换成 `--fail-count 1` 都能恢复（与 5xx/429 同构）。

**测试**：`LlmEmptyResponseTest`（真 HTTP 桩）钉住"空 body 说清是空的、带回状态码"与
"空 content 的阶梯恰好 3 次"；`TransientErrorTest` 补了 empty body 属于瞬时故障。

### 5xx 的覆盖（2026-11-11，同一个桩）

第五种剧本 `--fail 5xx`（=`500`，另有 `--fail 502`）：服务端错误，与 429 同属"等一会儿再试可能就好"。
两条路径各跑一次真实应用。

| 剧本 | 观察 | 结论 |
|---|---|---|
| 500 一次 | `政策 retrying（瞬时故障，1500ms 后）: LLM API error 500` → **1.5 秒后**重试成功；质量门 **7/7** | 退避生效，维度不丢 |
| 500 一直 | 2 次调用都 500 → `failed after 2 attempts`；质量门 6/7、降级 `[analyst_policy]` | 持续故障如实降级 |

**一个已知取舍**：持续 5xx 只有 **2 次**尝试（分析师层的 `maxAttempts()`），没有按次数递增的重试。
网关抖动通常几秒就恢复，2 次 + 1.5 秒退避能覆盖大部分；再多就是拿诊断耗时换一个不确定的恢复，
留作观察项 —— 如果线上真的常遇到"两次都 500"，再把 5xx 单独放宽成 3 次。

### 截断（finish=length + 半截 JSON）的覆盖（2026-11-11）

桩加第四种剧本 `--fail trunc`：HTTP 200、`finish_reason=length`、正文是**半截 JSON**
（字符串不闭合、对象缺右括号）—— 这正是模型 reasoning 吃满预算时回来的形状。

**实跑（修复前）**：政策只被调用 **1 次**，质量门 6/7、降级 `[analyst_policy]`。
原因有两层，都值得记：

1. **抬预算那套机制只对"正文为空"生效**：`callForContent` 只在 `content` 为空时才看
   `finish=length` 并翻倍 `max_tokens`。而更常见的形态是**正文非空但被截在字符串中段** ——
   它直接被当成"有内容"返回，然后解析失败。为一件事写的机制，漏掉了它的主要场景。
2. **失败不重试**：半截内容解析出 `{}`，不是异常，所以分析师的重试逻辑根本不触发。
   一次坏输出 = 一个维度没了。

**修法**：`finish=length` 一律抬预算重试（空或半截都算），预算到顶仍截断则**如实抛**
`LLM output truncated (finish=length, max_tokens=…)`；分析师层对"已到顶的截断"**不再重试** ——
否则会把同一条阶梯从头再走一遍。

**实跑复验**

| 剧本 | 修复前 | 修复后 |
|---|---|---|
| 截断一次 | 1 次调用，维度丢失（6/7） | **2 次调用**（抬预算 → 成功），质量门 **7/7** |
| 一直截断 | 1 次调用，维度丢失 | **3 次调用**（12288→24576→32768 后抛），6/7、降级 `[analyst_policy]` |

第三行值得单说：最初修完是 **6 次**调用（客户端 3 次 × 分析师重试 2 次），而重试必然重复同一阶梯 ——
纯浪费。加了"已到顶不重试"后回到 3 次。

**测试**：`LlmTruncationTest`（真 HTTP 桩）钉住"一次截断能靠抬预算救回"与"持续截断如实抛且最多 3 次请求"；
`RefusalRetryTest` 增加一条"已到顶的截断不再重试"。

**还有一个使用前提**：应用有分析师缓存，同一天对同一只股票再跑会命中缓存、**根本不发请求**。
第一次跑 429 持续故障时，政策是缓存的，桩看到 0 次调用 —— 验证时必须换一只当天没跑过的标的。

### 拒答路径的实跑验证（2026-11-11，确定性桩）

单测只能证明逻辑，证明不了"装配起来的应用到底怎么表现"。这次用一个**确定性拒答桩**
（本机 9099，政策提示词一律返回 `high risk`、其余返回合法 JSON）把整条链路跑通，
再把应用的 `LLM_BASE_URL` 指向它（`[config] LLM_BASE_URL ← 环境变量`，确认覆盖生效）。

**跑出来的结果（两次跑，分别暴露了一个问题）**

| 观察点 | 结果 |
|---|---|
| 政策节点打了几个请求 | **2 个**（拒答重试一次后停手，不是无限重打） |
| 日志措辞 | `政策 被模型端拒答，重试一次：模型拒答（供应商内容策略）：…` → `连续被模型端拒答，本维度缺失` |
| 质量门 | **6/7**（如实把政策算成不通过） |
| 完整性摘要 | 第一次跑：**降级节点为空**（见下）；修好后：`降级节点: [analyst_policy]` |
| 政策是否落缓存 | **0 个文件**（其余 6 位分析师都落了）→ 下次诊断会再试 |
| 诊断结论 | HOLD / 置信 50（其余维度由桩的 JSON 顶上） |

**第一次跑暴露的问题（已修）**：`CompletenessGate` 的 `ERROR_MARKERS` 只列了推理类节点
（collect/plan/trader/pm…），**没有七位分析师** —— 于是"政策这一维因拒答缺失"在 PM 的
上下文里完全看不到，而质量门那边是如实算的。修法：`ERROR_MARKERS` 由 `AnalystRegistry.ALL`
动态补全，摘要里把 `analyst_` 前缀去掉（对 PM 说话写成 `policy` 而不是 `analyst_policy`）。
新增 `CompletenessGateDegradedTest`：钉住"分析师失败进降级名单"，并逐个遍历七位角色 ——
漏一个就等于那个维度的失败永远看不见。

**工具已收入仓库**：`tools/llm-stub/LlmStub.java`（单文件，`java tools/llm-stub/LlmStub.java` 即可跑）。
默认"政策角色一律拒答、其余返回超集 JSON"，支持 `--port/--refuse/--refuse-text/--log`；
每次请求记一行到日志（`REFUSED:policy` / `OK:market` + 请求字节数 + 路径 + 返回内容头），
"某个节点到底打了几次"看这个文件就是答案。用法写在 README 的文档清单里。

**为什么是 Java 而不是 Python**：本机沙箱里 Python 起的监听端口**绑得通但连不上**，
Java 的可以（同样一行命令）。实测结论，不是偏好。

**入库后的复验**（用仓库里这份，重新起应用跑 `601988?mode=light`）：
`REFUSED:policy` **2 次**、其余角色各 1 次，完整性摘要 `降级节点: [analyst_policy]`，
结论 HOLD/50 —— 与手工版行为一致。

### 模型拒答与"格式坏了"要分开（2026-11-11）

端到端实跑的第二个发现：政策分析师曾以
`The request was rejected because it was considered high risk` 返回 —— **HTTP 200**，
既不是网络错误也不是 4xx，只能落进"内容不是 JSON"那条路。旧实现的后果有两个：

- 日志写 `parseJsonSafely both attempts failed`，节点降级成"政策分析暂不可用" ——
  **真实原因（供应商内容策略）在整条链路里看不见**，看着像模型偶尔抽风；
- 重试会拿同一提示词再打一次，而当时我们并不知道这是不是白费。

**做了三件事**

1. **`LlmRefusalException`** + `LlmClientDefault.looksLikeRefusal(...)`：识别供应商明确的拒绝措辞
   （`was rejected` / `high risk` / `cannot assist` / `无法协助` …）。**以 JSON 开头的一律不算**、
   普通非 JSON 文本也不算 —— 判据收窄，免得把真格式 bug 误判成拒答。
2. **拒答最多重试一次，然后把原因说清**：两次都被拒才认定本维度缺失，错误串写成
   `模型拒答（供应商内容策略）：<供应商原话>`（进 PM 上下文与界面），与
   `retry exhausted` / `unparseable LLM output` 区分开。
3. **错误数据不落缓存**：拒答走的是失败分支，`AnalystCache` 不会写入 —— 下次诊断会再试。

**一次被自己推翻的推断（记下来，免得下次又猜）**
最初我以为"主提示词里的列举（国际关系/出口管制/关税/制裁）触发了过滤器"，
于是给政策分析师写了一段中性退路提示词。写完直接拿两段提示词打供应商：

| 提示词 | 结果 |
|---|---|
| 主提示词（含上述列举） | **正常返回** JSON |
| 中性退路 | 正常返回 JSON |

也就是说 **拒答不是内容触发的**，多半是瞬时的策略判定 —— 同一段提示词换个时刻就能过。
于是退路提示词被撤掉（不为一个没被证实的成因留代码），改成"给一次重试"。
判据：`RefusalRetryTest` 钉住 maxAttempts=2 时调用 2 次后停手、错误串能分辨；
`RefusalDetectionTest` 钉住识别边界。

### 端到端实跑抓到：实时诊断的节点归因写进了 `_replay` 账户（2026-11-11）

架构改完八轮（S1–S6 + 调度器 + 账户分区），1379 个测试与五道守卫全绿，但**产品本身从没被
端到端跑过**。这次真的起了 jar、调 `GET /api/analysis/600519` 跑一次 full 深挖，抓到一个
单测永远看不见的 bug。

**证据**：诊断开始后，日志里出现
`[account] _replay 应用 2 个迁移`，而 `accounts/_replay/account.db` 的 `node_attribution`
当天多了 9 行、`accounts/local/account.db` 是 0 行 —— 一次**实时**诊断的节点归因
（"哪一步慢 / 烧了多少 token"的唯一来源）全写进了重放账户。

**根因**：`DiagnosisEngine` 有四个"不带 accountId"的便捷重载
（`diagnose(ticker, market, …)` / `diagnoseLight(ticker, market, …)`），它们默认落
`REPLAY_ACCOUNT`。这是给回测/重放留的，但 **HTTP/UI 的实时诊断恰好调的就是它们** ——
签名看起来人畜无害，运行期悄无声息。账户分区那轮修的是"读谁的数据"，这条是"写谁的账"，
同一族问题。

**修法：删掉重载，不标记 @Deprecated**

留着就会有人再调，而且编译期看不出来。四个重载删除后，编译器把**全部 15 个调用点**
（CN/US/HK 诊断、流式、报告、跨股对比、组合执行、自选批量）一次性列了出来，
每个都补 `accounts.currentId()` —— 该注入 `AccountStore` 的 7 个 handler 一并补上。
回测仍用 `diagnoseWithDate(...)`，它本来就没有账户。

**顺带**：`AnalysisMarketHandlers` 的两个 static 取数帮助方法原来直接用实例字段，
现在把 `AccountStore` 作为参数显式传下去（static 方法里没有隐式 this，这也避免了下一个人
"再补一个静态调用点"时看不到账户）。

**修复验证（同一次实跑，重启后 `mode=light`）**：

| | 修复前（full 深挖） | 修复后（light） |
|---|---|---|
| `accounts/_replay/account.db` 的 `node_attribution` | 25 行，`account_id` 全是 `_replay` | **0 行新增**（停在 25） |
| `accounts/local/account.db` 的 `node_attribution` | 0 行 | **15 行，`account_id` 全是 `local`** |
| `accounts/local/account.db` 的 `decision_ledger` | — | **1 条新账**（`as_of=2026-11-11`，HOLD / 62%，`source=diagnosis`） |
| 日志里的 `_replay` 字样 | `[account] _replay 应用 2 个迁移` | 0 次 |

**产品真的跑通了**：`GET /api/analysis/600519?mode=light` → HTTP 200 / 320 秒，
输出是一条有数据依据的结论 —— 贵州茅台 **HOLD / 置信 62% / 仓位 0**，理由里带着
"1439 元、安全边际 11–15%、ROE 24.5%、PE 21.9、合同负债 -74%、MA20 1374、RSI 超买"，
退出计划是"收盘跌破 1286 且批价/合同负债同步恶化则离场"。这条链路（数据采集 → 7 分析师 →
质量门 → 经理追问 → 决策 → 落库/记账/写记忆）一次走完。

同一次实跑还顺带验证了上一轮的**账户分区**：`accounts/local/diagnosis/{history,index,memory}`
都建起来了，旧的 `store/diagnosis/` 只剩两个缓存目录（analyst-cache / node-cache —— 它们本来
就是 PUBLIC），`accounts/local/diagnosis/memory/600519_value.json` 与
`history/CN_600519.jsonl` 都在账户目录里（后者是迁移过来的 11-09 那条）。

**另一个实跑发现（未改）**：政策分析师的提示词被模型端拒绝
（`The request was rejected because it was considered high risk`，10~11 秒后返回），
该节点按设计降级、整图继续（quality gate 6/7）。这是**供应商侧内容策略**，不是代码 bug；
要处理只能改写提示词（让它不出现"政策/监管/制裁"这类触发词），留作观察项。

### 取消：从"结果作废"到"真停手"（2026-11-11）

S1b 当时刻意只做了"取消 = 结果作废"：状态改成 CANCELLED，DAG 跑到自然结束再丢弃。
代价很实在 —— 一次 full 深挖 27 次 LLM 调用，用户点了停止之后照付钱。当时记的理由是
"真中断要穿透 DAG 的线程与 LLM 调用，风险高，**等形态被接受再做**"；
现在形态已经过完 S1–S6（run 契约、取消入口、HTTP、工具面都在用），这条可以收。

**做法：协作式取消，不是强杀**

| 环节 | 做了什么 |
|---|---|
| `runtime.run.RunCancellations` | 进程内取消信号登记处：`arm` / `cancel`（幂等，只算第一次）/ `isCancelled` / `clear`；未知 id 一律"未取消" |
| `runtime.run.RunScoped` | "我这次调用属于哪条 run" —— 让**监听器**带上 runId（监听器本来就是一次 run 一个），不改 `DiagnosisPort` 签名 |
| `AnalyseGraph` | 从 `RunScoped` 监听器取 runId 写进 `KEY.RUN_ID` |
| `TaskGraphDriver` | **每个节点边界**问一次取消；命中就 `ctx.stop()` 并跳过后续节点（引擎看到 stop 就不再调度） |
| `DiagnosisRunService` | 提交时 `arm`、取消时先置信号再落状态、结束（含失败）时 `clear` —— 不清会在长跑进程里越积越多 |

**粒度如实说**：已经发出的那次 LLM 调用会跑完，效果是"**最多再跑完当前节点**"。
更细要穿透到 HTTP 客户端，既不安全（请求已计费）也不确定（线程中断在各客户端语义不同）。
工具与文档措辞都改成这个口径，不再说"会跑到自然结束"。

**两层保护**：执行方及时停 → 省掉后续调用；没来得及停 → `finishIfActive` 仍会作废结果。

**测试**（7 条）：`TaskGraphDriverCancelTest` 用三条节点的直线图验证 ——
第一个节点里发起取消，后两个节点**一个都不跑**、`ctx.isStopped()` 为真；
并用两条反证钉住"没取消就全跑""没有 runId 的同步路径不受影响"（否则第一条可能只是"图本来就没走完"）。
`RunCancellationsTest` 覆盖登记不重置、取消幂等、清理。

### 上下文压缩评测：接上真实语料（2026-11-11）

**待办的触发条件其实还没到**：真实长会话仍只有 1 条（35 条消息 / 1125 字符的冒烟对话），
离"十几条、每条 ≥8 轮 ≥5000 字符"差得远。所以这一轮没有做"整批替换"（也做不了），
而是把**替换这条路修通**，让它从一次性手工活变成一条命令：

1. **导出脚本** `scripts/export-session-fixture.py`：读
   `accounts/<id>/sessions/<sid>/events.jsonl` 的 `message` 事件 → fixture JSON。
   - 默认阈值 `≥8 条消息 且 ≥3000 字符`（低于这个长度压缩根本不触发，导进来只是多跑一遍）；
   - **脱敏**：6 位股票代码做确定性置换（600519 → 606519，同码同映射），
     金额/日期/普通数字**原样保留** —— 它们才是被考的事实，抹掉就没有事实可考了；
   - `facts` 自动挑候选（日期 > 两位小数 > 长数字 > 代码），并写明"入库前人工确认 2–4 个"。
2. **语料分两档**：`context-recall/*.json`（合成，15 条，可复现无隐私）与
   `context-recall/real/*.json`（真实会话，导出）。评测代码同时加载两档，报告里标出来源。
3. **不再锁总数**：`fixturesArePresent` 从 `assertEquals(15, …)` 改成"合成 ≥12 且真实 ≥1"，
   并要求真实语料必须有 facts、≥8 条消息、带 note（可追溯来源与脱敏口径）。
   加一条真实语料**不需要改测试** —— 这正是当初那条待办想解决的事。
4. **接上了第一条真实语料** `real/real-local-main.json`：1125 字符压到 137（档 3），
   `606519` 与 `1444.99` 都还在。它的价值不是"投研内容"（那是冒烟对话），
   而是**真实形状**：短轮次密集中文、事实夹在闲聊里 —— 合成语料不会这么长。

**仍然待办的部分（有触发条件）**：真实会话攒到十几条长会话后，先跑 `scripts/check-real-corpus.sh`
（只检查、不导出；到触发线会打印完整命令），再跑一次
`python3 scripts/export-session-fixture.py --out jujin-agent-harness/src/test/resources/eval/context-recall/real`
把结果入库，再逐条人工确认 facts。届时可以考虑把合成语料降为"确定性底座"、真实语料做主力。

**触发条件盘点（2026-11-12）**：本机只有 `local/main` 一条会话（84 条消息 / 3932 字符），
凑不到"十几条长会话"，也不伪造。已把这条最新会话更新进 `real/`（facts 人工选 606519 / 1444.99），
P0 16/16、P1 7/7（真模型）通过 —— 只能算**单会话冒烟**，不是统计基线。
真实记忆语料同样缺：记忆库为空的（测试数据已清），本会话里的"记住"语句是测试指令，
不是有机偏好；真实记忆检索评测等真实使用积累 ≥20 条记忆、≥10 个真实提问后再做。

### 调度器：触发与任务定义分开（2026-11-11）

**问题**：`app.scheduler.ScheduledTasks` 里装着盘后采集的**每一个业务步骤** ——
指数 → 全市场 K 线 → 漂移重采 → 板块 → 两融 → 估值 → 预计算 → 回填 → 清理。
这些步骤之间的先后关系是**行情/量化知识**（指数要先于因子预计算、两融与估值都是日频盘后、
漂移重采是"除权后前复权整体过期"的兜底），写死在调度器里意味着换个入口（CLI 子命令、
独立 worker）就得把这段抄一遍。

**做法**：定义随所属域走，调度器只留**顺序、进度与通知**。

| 任务定义（新家） | 装什么 |
|---|---|
| `market.collect.MarketCollectionTasks` | 指数 / 增量 K 线 / 漂移重采 / 全量重采 / 板块 / 两融 / 估值 / 一致预期 |
| `quant.precompute.PrecomputeTasks` | 增量 `sync()` 与周级全量重算（窗口长度是量化口径） |
| `quant.score.BatchScoringTask` | 批量评分 + "回测在跑就让路"这条资源纪律 |
| `storage.maintenance.RetentionSweep` | 过期文件与库表清理、库膨胀判定（TTL 与阈值是存储口径） |

`ScheduledTasks` 283 → 176 行，只保留 `step()` 进度、任务顺序、预警通知与 L0 守卫的日志壳。

**撞上一条真规则**：`BatchScoringTask` 放在 `quant.score`（层次 3）却要问回测（`quant.backtest`，
层次 5）—— `check-packages` ② 当场拦下"低层依赖高层"。修法不是放宽层次，而是把需要的
**那一个问题**提成端口：`quant.contract.BacktestLoadPort`（"后台忙不忙"），
实现由装配层给（它本就同时知道回测与评分）。

**断言**（`check-retired.sh`）：`ScheduledTasks` 里不得出现具体采集/评分/预计算/清理服务的类型名
（`DataCollector`、`SectorCollector`、`BatchScoringService`、`FactorPrecomputeService`、
`PayloadStore`…）。反向验证：塞一句 `DataCollector` → 红并点名。

### 账户串味收口：诊断记忆 / 诊断历史 / 预警分区到 `accounts/<id>/`（2026-11-11）

S5 清点出三处**应为账户级、实际全局**的状态，这里把它们真正分区。

**做法（三处同一套）**

| 状态 | 新位置 | 路由/读写的口径 |
|---|---|---|
| 诊断记忆 | `accounts/<id>/diagnosis/memory` | 新增 `DiagnosisMemories`（路由）：`forAccount(id)` / `of(FlowContext)`；缺账户**响亮失败**，不静默回落 |
| 诊断历史 + 索引 | `accounts/<id>/diagnosis/{history,index}` | `DiagnosisStore` 的所有读方法加 `accountId`（`loadLatest/findCached/existsToday/loadRecent/query/queryRange`）；写本来就带 account |
| 价格预警 | `accounts/<id>/alerts.json` | `AlertService` 改为按账户懒加载；`check()` 返回 `Fired(accountId, alert)`，通知带上账户 |

**迁移**：三处都在**启动时**把旧全局数据搬进 `local` 账户（与自选/组合同一口径），
规则一致 —— 目标已有数据就不动（宁可不迁，也不要覆盖），搬空后删旧目录。

**关键设计**：账户维度**由目录承载**，类内不再判断"这是全局还是账户的"。判断一旦留在实现里，
必然有人绕过它。管线内账户来自 `KEY.ACCOUNT_ID`（`runGraph` 入口已归一化）；
HTTP 侧来自 `AccountStore.currentId()`。

**测试**（4 + 3 + 4 条，均是本次新增）：
- `DiagnosisMemoriesTest`：两个账户写同名标的互不可见、缺账户响亮失败、旧数据归入 local、
  已有账户数据不被覆盖；
- `AlertServiceAccountTest`：按账户隔离、删 A 不动 B、旧文件迁移、不覆盖已有文件；
- `DiagnosisStoreTest` 改成显式传账户。

`MemoryCatalog` 里三条 `risk` 清空，旧位置降级为 `legacy.*`（只服务迁移）；
`MemoryCatalogTest` 的"风险项必须非空"断言相应放开 —— 修好就该清。

**没做**：旧数据归属只能选一个确定答案（`local`），多账户老用户需要自己切到 local 再看历史；
那是迁移的固有限制，不是遗漏。

## 1. 已完成

### 命名：`InvestStyleProfile` → `InvestStyle`（2026-11-11）

**为什么改**（三条，按分量排）：

1. **消费方一直叫它 style**：23 个引用文件里，局部变量是 `style`(6) / `investStyle`(5) /
   `activeStyle`(2)，类型名是唯一还说 profile 的地方；
2. **`profile` 已被"关于某个主体的资料"占用**：`PmProfile`（PM 档案：身份 + 判断史 + 校准）、
   用户画像（`UserProfileStore`）。而 `InvestStyle` 恰好**不是**关于谁的资料 ——
   它是一份常量章程（`MOMENTUM / VALUE / GARP / QUANT`），不随主体演化。
   同一个词两种语义，读 `Dossier(InvestStyle profile, …)` 会以为两者同类；
3. **不引入新词**：配置键 `INVEST_STYLE_ID`、`KEY.INVEST_STYLE_CTX`、`stylePreface()`、
   参数 `investStyle` 早就是 style —— 改名是把不一致收掉，不是换词。

**一并改的同类项**：`defaultProfile()` → `defaultStyle()`；
内部 `RiskProfile` → `RiskLimits`（它是仓位/回撤/止损三个**上限**，不是档案）、
`TimeProfile` → `Horizon`（默认周期 + 波段超时）；`PmProfile.Dossier` 的分量
`profile` → `style`。

**断言**：`check-retired.sh` 加了 `InvestStyleProfile` 与 `defaultProfile` 两条防复活
（只扫 `src/main` 的代码，历史文档里的旧名不受影响）。

**判据（写进本文件，供以后起名时对照）**：`Profile` 只用于"关于某个主体的资料"
（`PmProfile`）；**定义/章程**用 `Style` / `Spec` / `Rules`，不要用 `Profile`。

### S6：时间的唯一来源（2026-11-11）

> 目标结构里这一节的**标题写"时钟"、正文写的是"调度器的触发与任务定义分开"** ——
> 两者不是一件事。按标题做了时钟；调度拆分留在待办（见下），因为它是另一轮的结构改动。

**顺手修掉一个真 bug**：`LedgerBackfill.judgeRoles` 用 `LocalDate.now()` 判"哪些角色判责到期待办"，
而决策回填用的是调用方传入的 `today`。回测/重放时两者不同源 —— 同一批数据，决策按回测日结算、
角色判责按今天取待办，落成两个日期。改成透传 `today`。
**它不需要时钟，需要的是"别自己取时间"** —— 这也说明"注入时钟"并不是唯一解，
先问"这个日期是不是本来就该由调用方给"。

**做了三件事**

1. **时间端口**：`java.time.Clock` 在装配处绑定（`AgentWiring`），需要"今天"的组件注入它。
   时区刻意用**系统默认**而不是 UTC —— `LocalDate.now()` 原来的口径就是本机时区，
   换 UTC 会让 A 股用户在北京时间 08:00 前拿到"昨天"，交易日与过期日整体前移一天。
2. **改了四处业务日期**：`DiagnosisMemory`（过期判断，8 处）、`MemoryFileIO`（旧条目推算过期日，2 处）、
   `DiagnosisStore`（缓存命中与 asOf 兜底，2 处）全部改成注入时钟的 `LocalDate.now(clock)`。
   两个原本是 `static` 的辅助方法（`asOfDate` / `legacyExpiresAt`）随之变成实例方法。
3. **`Instant.now()` 不动**：那种"这行是什么时候写的"是**时间戳**，不是业务日期；
   注入它只增加噪声，不增加可测性（判据写在守卫注释里）。

**断言（`check-packages.sh` ⑫）**：`judgment` 与 `assess/store` 主源码不得出现 `LocalDate.now()`；
并要求这两处至少有 3 个 `LocalDate.now(clock)` 调用点（扫不到就红）。
反向验证：往 `LedgerStats` 塞一个 `LocalDate.now()` 常量 → 红并点名；撤掉即绿。

**新增测试** `MemoryClockTest`（3 个）：同一份落盘记忆，用两个不同的固定时钟读 ——
`2026-01-08` 仍在 prompt 里、`2026-02-08` 已被过滤；并反证"若用墙上时钟，这条早已过期"
（今天 2026-11-11），以及"过期日不随读取时刻漂移"。

### S5：状态归属账本 —— 回答"这个状态该写到哪个作用域"（2026-11-11）

**做法改了**：目标结构写的是"一个 `Memory` 门面 + 四个作用域枚举"。清点之后只做了后者 ——
**归属账本**（`storage.memory.MemoryCatalog` + `MemoryScope` + `MemoryDomain`），不做通用门面。

- 不做门面的理由：四种作用域的读写强行收成一个接口，等于要求所有 store 都长成键值对 ——
  而它们有的是 JSON 文档（诊断记忆）、有的是 SQLite 表（账本）、有的是目录树（会话）。
  形式统一了、语义反而丢了。**要收口的是归属，不是 API。**
- 作用域多一个 `INSTANCE`：`runtime/` 下的 run 记录、checkpoint、回填进度既不属于账户
  也不属于任何人；塞进 `PUBLIC` 会让"可跨机共享的公共知识"和"本机运行痕迹"混成一类。

**清点出来的三处真问题（登记为 `risk`，本轮不改行为）**

| 状态 | 现状 | 后果 |
|---|---|---|
| `diagnosis.memory` | 完全无账户维度 | A 账户的诊断会成为 B 账户的"上次经验/反思/校准" |
| `diagnosis.history` | 写入带 accountId、读取（`loadLatest`/`loadRecent`）不带 | 多账户下读到的是谁的最新诊断，取决于落盘顺序 |
| `alerts` | 单一全局 JSON，`AlertService` 全程不接触 accountId | 多账户下"我的预警"其实是大家的 |

修法都要配磁盘迁移与兼容读（分区到 `accounts/<id>/`），是独立的一步；`scope` 一栏写的是
**应该**，不是现状 —— 把 scope 改成现状会直接失去分类的意义。

**断言（`MemoryCatalogTest`，5 条，绑 `verify`）**

- 反射扫 `StoragePaths` 里所有 `STORE_/MARKET_/RUNTIME_/OUTPUTS_/DB_/ACCOUNTS_` 常量，
  **没登记的常量会红并点名** —— 反向验证：临时加一个 `STORE_PROBE` → 红在
  "这些落盘位置没有登记归属：[store/probe]"；
- 标成 `ACCOUNT` 的必须真住在 `accounts/` 下（迁移源头 `legacy.*` 与已登记风险项豁免）；
- 风险项必须是"应为账户级、现状不在 accounts/ 下"这一类 —— **双向棘轮**：修好之后
  路径变了测试就红，逼着清空 `risk`；
- `TURN` 不落盘，账本里出现 TURN 条目即判错作用域。

**"上层不依赖具体 store"**：验收要求的棘轮其实已经在 ⑥（端口化债务零容忍）。
本轮把它从 `abilities/app` 扩到 `harness/session`（两处本来就是 0），
"这个状态属于谁"从此在**读写路径**上也只有一种答案。

### S4：`judgment` 独立 —— 判断的闭环只有一个主人（2026-11-11）

**问题**：这个 agent 的价值在"判断被兑现"，但那件事分居三处 ——
`abilities.support.ledger`（回填 `LedgerBackfill` / 统计 `LedgerStats` / 心法 `PlaybookGenerator`）、
`assess.profile`（校准 `ConfidenceCalibrator`）、以及各处零散统计。
**谁都能改，谁都不负责闭环**，而它们改的是同一个东西的定义："这个判断算不算对"。
一次口径漂移（把未到期的当 0 收益）会同时污染胜率、校准曲线和心法条目。

**做了什么**：新建模块 `jujin-agent-judgment`（16 个模块），四个环节归位：

| 环节 | 类 |
|---|---|
| 到期回填（结算） | `LedgerBackfill` |
| 履历统计 | `LedgerStats` |
| 置信度校准 | `ConfidenceCalibrator` |
| 心法沉淀 | `PlaybookGenerator` |

依赖只有 `storage`（读写契约）/ `ledger`（决策与归因账本）/ `quant`（策略持仓周期 → 回填 horizon）
+ 框架。测试跟着类走（5 个 ledger 测试 + `ConfidenceCalibratorTest`）。
留在原处的两处，理由写在 `judgment/package-info.java` 里：
- `LedgerImport`（外部成交导入）是**数据入口**，不是判断闭环；
- `PmProfile`（PM 档案）留在 `assess.profile` —— 它的档案要带流派配置 `InvestStyle`，
  搬过来会让 judgment 反向依赖 assess。方向是 `assess → judgment`（消费校准与统计）。

**断言**（`check-retired.sh`）：`judgment` 不得 import `assess / abilities / harness / app /
content / market / indicators / session / effects / runtime / account / cli` 中任何一个。
反向验证：往 `LedgerStats` 塞一行 `import ...assess.core.KEY` → 立刻红。

**验收对照**："其它模块读校准必须经它" —— `PmProfile` 现在 import `judgment.ConfidenceCalibrator`，
校准只有这一份实现；"不依赖 delivery" —— 本项目没有 delivery 模块，等价断言是"不认识
工具面（abilities）与界面（app）"，已由上面的层断言覆盖。

### S3c：提示词正文搬进 render —— 节点只负责取数（2026-11-11）

**问题**：改一句措辞要动节点实现。收口前 `assess.analyst` / `assess.debate` / `assess.manager`
一共 **14 个文件**带提示词正文（7 位分析师 + 4 个辩论席 + 经理 + 2 个提取器），
评审时分不清一处改动是**行为变化**还是**文案变化**。

**做了什么**

| 从 | 到 | 内容 |
|---|---|---|
| `analyst/*Analyst.prompt(Market)`（7 个） | `render.AnalystPrompts.forRole(role, market, style)` | 岗位说明正文 |
| `analyst/CatalystHunter`、`AssumptionExtractor` 的静态常量 | `render.AnalystPrompts.catalyst()/assumptions()/assumptionsShort()` | 两个提取器的整段系统提示词 |
| `analyst/AnalystBase.systemPrompt/追问消息` | `render.AnalystPrompts.systemFor(...)` / `.followup(...)` | 装配也从 `analyst` 挪走 |
| `debate/DebateBullBear.debatePrompt`、`DebateRisk.riskPrompt`、`DebateNeutral.neutralPrompt`、`Observer.aiguPrompt` | `render.DebatePrompts.bullBear/risk/neutral/observer` | 六个席位的正文 |
| `manager/ResearchManager.prompt` | `render.ManagerPrompt.manager` | 经理正文 |

`AnalystBase.prompt(Market)` 变成 `final` 并按角色取正文 —— 分析师类里再没有提示词，
只剩"取什么数据、怎么算、写哪些键"。顺带把 `DebateBullBear.buildAnalystReportContext`
（七份报告的上下文块）搬进 `render.ContextBlocks.analystReports`，切掉 `analyst → debate`
这条反向依赖：它是**渲染**（把 ctx 排成一段中文），不该住在辩论席里。

**断言**

- ⑨ 收紧：不止 `PromptRules`，`SystemPrompts.system|user` 的**调用**也只许在 `assess/render`
  （正文与拼装两件事分开判：⑨ 管"怎么拼"，⑪ 管"拼什么字"）；
- ⑪ 新增：`analyst / debate / manager / node` 四个包里**一个 text block 都不许有**
  （散文式正文一律在 render），并要求 render 里至少 3 个文件含正文 —— 扫空即红。

反向验证：往 `DebateNeutral` 塞一个探针 text block + 一句 `SystemPrompts.system("x")` →
两条都红；撤掉 → 绿。

**新增测试** `AnalystPromptsTest`（5 个）：七个角色 × 三个市场都有非空正文且声明了输出字段
（空正文不会报错，只会让模型答得很差 —— 没有断言就永远发现不了）、未登记角色响亮失败、
**流派只影响基本面那一段**（其余角色换流派必须逐字相同）、`systemFor` 纪律块在最前且带统一上限、
`followup` 正文在前。

**已知残留**：`store/DiagnosisMemory` 仍有 3 段记忆/复盘模板文本 —— 那是"历史数据的展示口径"，
跟 store 的职责一起定，不随提示词走（已在 ⑪ 的注释里写明）。

### S3b：`graph` 撤销 —— 图机不认识节点（2026-11-11）

**问题**：`assess.graph` 一个包同时装了三件事 —— 图机（driver/拦截器）、装配（`GraphSetup`
构造器逐个注入 20 个节点 + `plannedHandlers()` 里 20 行 `m.put`）、编排（`AnalyseGraph`）。
于是"加一个分析师"要改三处（类、接线、装配器），"图与节点之间有没有边界"这件事被一张
手工表抹掉了。

**拆成三层，方向单一**

| 包 | 装什么 | 认识谁 |
|---|---|---|
| `assess.flow` | `TaskGraphDriver`（`@name` → 执行体）、`GraphSource`（读 JSON、回答"图引用了哪些名字"）、`NodeAttributionInterceptor` | **只认名字** |
| `assess.assembly` | `PipelineAssembly`（合并名字表 + 与图交叉校验 + 契约校验 + 一次性注册）、`AnalyseGraph`（跑一次诊断） | 认 `List<Analyst>` 与 `List<TaskProvider>` 两个接口 |
| `assess.node` | 新增 `NodeTasks implements TaskProvider`（原 `plannedHandlers()` 里非分析师那一半）；`QualityGuard`/`CompletenessGate` 迁入 —— 它们产出 `NodeOutput`，本来就是**节点**，不是图机 | 认识节点（它就是节点） |

`assess.graph` 包撤销。

**两处反转**

- 分析师：装配器不再逐个注入，改为从容器已有的 `List<Analyst>` 展开成 `analyst:<role>`
  （`analyst_technical` → `technical`，这是全管线唯一一次"两种名字"的换算，放在装配器里）。
  加一个分析师 = 写类 + 接线里 `contribute(Analyst.class)`，装配器不动。
- 其余节点：`NodeTasks` 声明名字，装配器只认 `TaskProvider` 接口。加一个任务 =
  写 provider / 扩 `NodeTasks` + `contribute`，装配器不动。

**校验顺序仍是"先验后注册"**（旧顺序失败后会持续死于 "already registered"，把真因永久掩盖）；
新增两条更早的失败：提供者一个任务都没给、两个提供者撞名 —— 都在装配期抛，不做静默覆盖。

**断言（`check-packages.sh` ⑩）**

- `assess/flow` 不得 import `node/analyst/debate/manager/render/store/engine/assembly`；
- `assess/assembly` 不得 import 具体分析师类或 `debate`/`manager`（只许 `Analyst` 接口）；
- 两条都带"扫不到就红"（`flow` 文件数 < 2 即报错）。

反向验证：往 `flow` 里塞一个 `node` import → 红；往装配器塞 `AnalystMarket` → 红；
把文件数阈值调到 99 → 红；撤掉 → 绿。

**新增测试** `PipelineAssemblyTest`（4 个，无需容器）：缺名字时报错逐条列名、撞名即拒、
空提供者视为接线错误、`GraphSource.referencedTasks()` 恰好 30 个（换图时这条先变，
提醒同步装配与文档）。

**验收对照**：换一张图（JSON）→ 不动任何节点代码 ✓；加一个分析师 → 不动装配器 ✓；
改措辞 → 只动 `render`（S3a）✓。**没做到**的是"加一个分析师不用写接线"——容器没有
扫描式注册，`contribute` 那一行仍在接线里（这行是显式清单，保留）。

### S3a：提示词装配的唯一落点（2026-11-11）

**问题（实测，不是猜想）**：输出纪律块 `PromptRules.JSON_OUT` 在 9 个类里各拼一次，
**14 处系统提示词里只有 `AnalystBase` 那 1 处把纪律块放在最前**，其余 13 处都是
`正文 + JSON_OUT`。DeepSeek/GLM 用的是 exact-prefix 缓存，正文从第 0 个字符就分叉 →
最长公共前缀 ≈ 0。分析师节点当年因此只有 1–7% 命中率（`AnalystBase` 的注释记着这次修复），
而 **debate / observer / manager / plan / trader / pm 一直没人修**，仍在低位。

**改了什么**

- 新增 `assess.render.SystemPrompts`，两个方法就把两种用法分开：
  - `system(body, caps...)` —— 纪律块在**前**（系统提示词的常态）；
  - `user(body, caps...)` —— 纪律块追加在**尾**（单轮用户消息：定向追问、复盘反思。
    这些消息的正文就是这只股票的上下文，前缀本来就不共享，把纪律块提前只会挤开数据）。
- **17 处装配全部改走它**：`AnalystBase`(2)、`CatalystHunter`、`AssumptionExtractor`(2)、
  `Observer`、`DebateNeutral`、`DebateRisk`(3)、`DebateBullBear`、`ResearchManager`、
  `DiagnosisPrompts`(5)。
- 顺手删掉一处死格式化：`PromptRules.JSON_OUT.formatted(label)` —— JSON_OUT 里没有占位符，
  参数被 `String.formatted` 静默丢弃（不报错，所以一直没人发现）。

**撞上的包级环**（`check-cycles` 当场拦下：`render ↔ analyst`、`render ↔ debate`）

环的根因不是"谁调得多"，而是**职责放错位置**：

| 反向边 | 原样 | 修法 |
|---|---|---|
| `render → analyst` | `ReportGenerator` 用 `AnalystMarket.ROLE` 做中文名映射 | 改用 `core.AnalystRole.*` —— 它本来就是这批角色名的唯一定义处 |
| `render → debate`（及 analyst） | `PmPrompt` 调 `Observer/DebateNeutral/AssumptionExtractor/CatalystHunter.buildContext` 与 `DebateSummarizer` 拼 PM 的用户消息 | 这些方法不碰 LLM、不取数，只做"把 ctx 排成一段中文" —— 属于渲染：搬进 `render.ContextBlocks`(4 个) + `render.DebateSummarizer`(包移动) |

搬完方向变单向：**节点生产事实，render 决定怎么说**。`node` 那两个消费方（`PlanMaker`、
`ResultAssembler`）跟着改成调 `ContextBlocks`。

**断言（`check-packages.sh` ⑨）**

- `assess/render` 之外不得出现 `PromptRules` —— 想加提示词只能经 `SystemPrompts`；
- `analyst / debate / manager / render` **四个包各自必须有** `SystemPrompts.system|user` 调用点。
  这一条防的是"断言变成摆设"：只写前半句，把四处装配删光也照样绿。

反向验证：在 `DebateBullBear` 里写一行 `PromptRules.JSON_OUT` → 红；把包列表塞一个不存在的包 → 红；
撤掉 → 绿。

**新增测试** `SystemPromptsTest`（6 个）：顺序（系统提示词纪律块在前、用户消息在正文之后）、
无 caps 时不追加、`null` 正文、以及**拿真实提示词断言** —— `DiagnosisPrompts.plan/trader/pm`
在所有市场下都以纪律块开头，且纪律块只出现一次（正文里再抄一遍 = 又造一个漂移点）。

**刻意没做（留给 S3c）**：提示词**正文**仍住在各节点类（8 个分析师各一个 `prompt(Market)`）。
S3a 收的是"怎么拼"，正文搬迁跟 `nodes` 拆分一起做；在此之前改措辞仍要动节点类。

### S1b 第二步：取消的入口（工具 + HTTP）（2026-11-11）

契约与状态机之上补两个入口，仍然只做"取消即结果作废"（**真停手见 2026-11-11 的后续**）。

| 入口 | 内容 | 关键决定 |
|---|---|---|
| 工具 `run_cancel` | 模型可停掉自己提交的深挖 | 措辞必须说**"结果不再采用"**，不能说"已停止执行"——后者暗示算力省了，前者才是事实 |
| `GET /api/runs/{id}` | 界面查一个 run（status/step/stepsDone/elapsed/summary/error） | 状态名原样给（`QUEUED`/`RUNNING`…），人话由界面说；分类不留给前端猜 |
| `POST /api/runs/{id}/cancel` | 界面取消 | 已终态返回 **409 而不是错误**：那是既成事实，客户端据此提示"已结束"，不该重试 |

**敏感性标 `WRITE`**（它改变持久状态）。这带来一个已知取舍：无人值守任务默认没有写权限，
所以**跑飞的 run 无法自我取消**，会一直烧到结束。要么把 `run_cancel` 加进
`ApprovalPolicy.unattended` 的白名单，要么等真中断落地时一并处理——这条写进 javadoc 了，
不留成暗坑。

**测试 +3**：取消成功时输出含"结果不再采用"且**不含"已停止执行"**、对已结束的 run 说明它现在是什么状态、
缺失/非法/空 runId 三种回应。

路由 125 → 127（`RouteGuardTest` 与 `docs/openapi.json` 同步；后者 diff 就是这次 API 变更单）。

### S1b 第一步：取消 = 结果作废，不是立刻停手（2026-11-11）

**本期语义**：`cancel` 只把状态落成 `CANCELLED`，**正在跑的 DAG 不会被掐断** ——
它会跑到自然结束，然后由执行方发现"已是终态"而**丢弃结果**。

为什么先这样：真正中断要穿透 DAG 的线程与 LLM 调用，风险高；而"用户点了停止，
结论就不再冒出来覆盖他的判断"这件事**本身已经解决了体验问题**。
> **2026-11-11 已补**：形态被接受后做了真停手（协作式，节点边界生效），见上「取消：从"结果作废"到"真停手"」。

| 层 | 改动 |
|---|---|
| `runtime.run` 契约 | `boolean cancel(RunId, reason)`：**返回布尔而不是抛** —— 已终态返回 false（调用方回 409），只有"取消生效"才 true |
| `FileRunStore` | `cancel` 先读状态再落 `CANCELLED`；读与写之间的竞态由迁移校验兜住，catch 掉按"没取消成功"返回 |
| `DiagnosisRunService` | 新增 `cancel(...)`；执行体改用 `finishIfActive(...)`：落终态前先读，**已是终态就丢弃结果**（并吞掉迁移异常——结果作废是预期，不是故障） |

**状态机不变**：`QUEUED/RUNNING → CANCELLED` 合法，任何终态 → `CANCELLED` 非法
（"成功之后不能改口说取消了"）。这条在 `RunContractTest` 里有专门用例。

**测试**（+5）：取消把 RUNNING/QUEUED 迁到 CANCELLED 且带原因、已终态再取消返回 false 不改状态、
不存在返回 false、契约层的可达性矩阵，以及最关键的一条——**取消后执行体跑完不许把 CANCELLED 覆盖成 SUCCEEDED**。

### S1 第六步：验收 —— 在真容器里跑通（2026-11-11）

`ContainerWiringTest`（真启一次应用）新增三段断言，验的是"装配起来真的能用"：

| 断言 | 验什么 |
|---|---|
| 启动前埋一条 `RUNNING` 的 run，启动后必须是 `INTERRUPTED` 且带 error | 启动钩子**真的注册了、顺序对了、改写生效了** |
| 新的 run 能 `create → markRunning → finish(SUCCEEDED)` 并读回 | `RunStore` 在容器里可用、文件落在测试家目录 |
| `DiagnosisAbility.toolsFor(...)` 含 `run_status` | `RunStore` 真的注入到了能力层（不是只绑了没人用） |

**这一步抓到一个静默失效**，值得单独记：

第一版钩子是这样写的——

```java
var store = c.get(RunStore.class);
if (store instanceof FileRunStore files) { files.sweepInterrupted(); }   // ❌
```

测试红了，而且**日志里什么都没有**。加探针才看到真相：容器返回的是 `$Proxy41`（接口代理），
`instanceof 实现类` 永远 false —— 钩子确实在跑，只是每次都被这个判断静默跳过。

改法不是"加个 else 打日志"，而是**把动作收进契约**：`RunStore.interruptLeftovers(reason)`。
理由：这是实现内部的批量动作，实现方最清楚怎么写安全；而调用方**不该靠认实现类**去干活。
（顺带一提，"按类型判断"这种写法在这里天然不可靠：容器要给接口做代理，代码却按类判断。）

### S1 第五步：两条断言把新形态钉住（2026-11-11）

形态改完不写断言，等于等下一次"顺手"把它改回去。新增 `check-packages.sh` **⑦**：

| 断言 | 内容 | 反向验证 |
|---|---|---|
| a | `graph.full(` **只许出现在 `DiagnosisRunService`** —— 工具里直接调 = 一次工具调用占住一轮 | 塞一行 `if (false) graph.full(...)` 进工具 → 立刻红 |
| b | `abilities` 主源码**不得裸建线程/池**（`new Thread(`、`Executors.`）—— 执行必须经 runs | 塞一个 `Executors.newSingleThreadExecutor()` → 立刻红 |

**同时删掉了一条与不变式冲突的退路**：前一版在没有 run 服务时让 full **退回同步执行**（并打 ⚠️ 提示）。
那等于给"占用整轮数分钟"留了一条可选路径 —— 这次改动的全部价值就是消掉它。
现在没有 run 服务时 full **明确拒绝**，并提示可先用 `light`。

> 这条自纠值得记：我当时的理由是"测试与离线也能跑通 full"，听起来是兼容性考虑，
> 实质是**在不变式上开口子**。断言 a 一写就暴露了这件事 —— 允许同步退化，
> 就永远写不出"full 只在一处执行"这条断言。

**测试随之调整**：`fullIsExplicitChoice` 改为断言"提交了 run 并返回 runId"（旧断言是"端口被调用了一次"），
新增 `fullWithoutRunService_isExplicitlyRejected`（明确拒绝且**零次同步调用**）；
原"full 失败提示 light"的用例移除，失败语义已由 `DiagnosisRunServiceTest` 覆盖。

### S1 第四步：工具面切换（2026-11-11）

**这一步开始改变对外行为**：`deep_diagnosis` 的 `full` 不再等结果。

| 工具 | 变化 |
|---|---|
| `deep_diagnosis` | `light` 不变（同步、几十秒）；`full` 改为**提交 run 并立刻返回 runId** + 怎么查结果。多只时逐只提交，各有各的 runId |
| `run_status`（新） | 按 runId 查状态/进度/结论；七种状态措辞**两两不同** |

**七态的措辞是这条工具的主要价值**，三组最容易混的各自点破：

| 状态 | 输出口径 |
|---|---|
| `QUEUED` | "排队中，还没开始执行 —— 稍后再查，不要重复提交" |
| `RUNNING` | "执行中（步骤 X，已完成 N 步，已用 Ns）—— 不要重复提交" |
| `FAILED` | "失败：原因。**这不是「没有风险」，是这次没跑出来**" |
| `CANCELLED` | "已取消（主动停止）—— 不是失败，可重新提交" |
| `INTERRUPTED` | "被中断（进程退出或重启打断了它）—— 不是诊断失败，也不是「没有风险」" |
| `SKIPPED` | "未启动（原因）—— 它根本没有跑，既不是失败，也不能当成任何结论" |

**退化路径明说而不静默**：未装配 run 服务时（测试/离线），`full` 退回同步执行，
并在输出**开头**打 `⚠️ run 服务未装配，本次退回同步执行（会占用本轮，可能数分钟）`。
静默退回等于把"占用整轮"这件事藏起来 —— 那正是这次要改掉的东西。

**测试 5 例**：用卡在 latch 上的假端口证明 full 提交即返回（< 1s）、light 仍同步且不含 runId、
七态措辞两两不同（用 `HashSet` 校验）、失败/中断/未启动都必须说"不是风险结论"、
`run_status` 对缺失/非法 runId 的三种回应。

### S1 第三步：DiagnosisRunService —— 提交即返回（2026-11-11）

把"深挖一次"从**工具调用**变成**一次 run**。**仍未改动工具面**（`deep_diagnosis` 还是同步的），
这一步只把 run 这条路建通并测透。

| 实现 | 要点 |
|---|---|
| `submit(...)` | 落一条 `QUEUED` 的 run，把执行丢给**虚拟线程**，方法立刻返回快照 |
| 执行体 | `graph.full(...)` → `SUCCEEDED + 摘要`；异常 → `FAILED + 原因`；返回 null → `FAILED + "不算作没有风险"`；中断标记 → `INTERRUPTED` |
| 进度 | DAG 的 `start` 事件更新步骤名，`done` 事件**计数**。**百分比不直接当 stepsDone** —— 步数是事实，百分比是估计 |
| 摘要口径 | `DiagnosisSummary` 从 `DiagnosisAbility` 抽出来，工具与 run 共用一份（否则迟早出现"工具说 A、run 说 B"） |

**测试 5 例**，核心那条是"**DAG 还在跑的时候 `submit` 已经返回了**"——用一个卡在 latch 上的假端口证明，
而不是靠计时猜。其余：成功带摘要、异常带原因、null 结果不算成功、run 带 kind/account。

**踩到一个已知坑**：测试放行后台线程后没等它结束，`@TempDir` 清理时目录还被写 → 报
`Failed to close extension context`。和当年 `ApprovalExpiryTest` 的竞态同一个形状 ——
**凡是起了后台线程的测试，结束前必须等它到终态**，否则失败只会在全量跑时偶发。

> 一处与清单不同的实现：进度**没有**复用 `app.scheduler.TaskProgress` —— 那个类在 app 模块，
> abilities 不能依赖它。改走 `RunStore.progress()`，语义也更正：进度本来就该落在 run 上。

### S1 第一步：run 的契约与文件实现（2026-11-11）

目标结构见 `docs/target-structure-2026-11-11.md`。这一步只把**形状**立起来，**没改任何现有行为**。

| 层 | 做了什么 |
|---|---|
| `runtime.run` | `RunStatus` 七态 + `RunId` 值类型 + `RunHandle` 只读快照 + `RunStore` 端口。runtime 不认识任何具体 `kind`（否则"与框架无关"不成立） |
| `storage.db` | `FileRunStore`：`<私有根>/runtime/runs/<id>.json`，一条 run 一个文件、原子写；`sweepInterrupted()` 把残留非终态改写成 `INTERRUPTED` |
| `app` | `RunStore → FileRunStore` 绑定 + 启动钩子 `agent.runs.sweep`（在存储预热之后、调度器之前） |

**三条不变式放在构造器里，不放在文档里**：`FAILED` 必须带 `error`、终态必须有 `finishedAt`、
非终态不得有 `finishedAt`；`RunStatus.canMoveTo` 拦住"终态诈尸"（失败后又被改成成功 = 账本说谎）。

**一处依赖方向的调整**：`storage` 现在依赖 `runtime`，`check-retired` 的"存储层不得依赖上层"清单里
去掉了 `runtime`。理由是方向本身：`FileRunStore implements RunStore` 是**适配器 → 端口**，
而 runtime 零内部依赖，不是"上层"；把它算作越界等于要求适配器住进内核。

**测试 11 例**（`FileRunStoreTest`）：原子写后原样读回、`markRunning` 幂等、进度**只增不减**、
终态不可回退（反向验证过：去掉校验 → 立刻红）、`FAILED` 无原因被拒、
`QUEUED` 可直接 `SKIPPED`（没启动 ≠ 跑过）、**重启把残留改写成 `INTERRUPTED`**、
坏文件跳过而不抛、`recent` 按账户过滤且新在前。

### M1：端口化债务清零（22 → 0，2026-11-10）

**一句话**：`abilities` 与 `app` 不再有任何一处绕过端口去读写 `storage.db` 的表级实现；
基线文件清空，守卫从"新增即红"切成**零容忍**。

| 项 | 值 |
|---|---|
| 起点 → 终点 | **22 → 0**（分层后 abilities 9 个 / app 13 个文件直连） |
| 批次 | 归位两批（`ledger` 15、`ScheduleStore` 12）+ 端口三批（P0 11、P1 3、P2 1、P3 0） |
| 新增端口 | `FactorMaintenancePort`、`KlineMaintenancePort`、`PlaybookLifecyclePort`、`DataCoveragePort`；补全 `SectorPort`/`PlaybookPort`/`AnnouncementPort` 的取数侧 |
| 保证方式 | `check-packages.sh` ⑥（零容忍）+ 反向验证 + 空基线自检；CI 每推一次跑一遍 |
| 细节 | 见下文「端口化债务清零：22 → 0 的全过程」与 P0/P1/P2/P3 四节 |

**它证明的三件事**（比数字更值得记住）：

1. **"端口不够用"三次里有三次是"端口只建了一半"** —— `SectorPort`（只有 `latestDate`）、
   `PlaybookPort`（只有 `activeLines`）、`AnnouncementPort`（只有 `latestDate`）：
   建端口时只想到一个消费者，取数那侧只能绕过。修法是**按消费者两侧各建一个形状完整的端口**。
2. **归位比抽象更根治** —— `ledger` 与 `ScheduleStore` 两批降了 8 条，一条端口都没抽：
   把 store 放回它该在的模块，依赖自己就消失了。
3. **零容忍比棘轮省心** —— 基线清空后 `port-debt.txt` 只剩"豁免登记"一个用途；
   代价是文件被移动/改名到 `abilities`/`app` 时会误报一次（已写进守卫表的误报边界）。

**唯一例外（写死在守卫里）**：`AccountDatabases`（按账户开库的句柄）与 `WriteGate`（写闸）
是存储基础设施，不是表级实现 —— 住在 app 的私有 store 必须用它们开自己的库，不算债务。

### S2：`effects` 抽出 —— 内核只认"批不批"，不认识"怎么批"（2026-11-11）

目标结构里 S2 原本写的是"把 `runtime.tool` 整包搬到 `effects`"。**开工第一步就发现那样会成模块环**：

- `AgentLoop`（内核）要调工具 → 需要 `Tool`/`ToolRegistry`；
- 而 `effects` 要用 `ToolSpec`/`Sensitivity`（在 `runtime.core`）；
- 两边互相需要 = **Maven 直接拒建**。

**改成端口倒转**，这也是更正确的方向（内核定义端口、效果层提供实现）：

| 位置 | 内容 |
|---|---|
| `runtime.tool.ToolGate`（新端口） | `Decision decide(ToolSpec)` + 三值 `ALLOW/ASK/DENY` + `permissive()` 默认实现 + `decide(Tool)` 便捷重载 |
| `runtime.loop.AgentLoop` | 字段类型 `ApprovalPolicy` → `ToolGate`，默认 `ToolGate.permissive()` |
| `jujin-agent-effects`（新模块） | `ApprovalPolicy implements ToolGate`（permissive/readOnly/confirmWrites/unattended 四档）、`ApprovalGrants`（从 `harness.approval` 迁入） |

**收益**：内核不再认识"按敏感度分级 + 名字白名单"这套规则——它只问一个问题。
以后加"按账户授权""审批卡片超时"这类策略，改的是 `effects`，内核一行不动。

**断言 ⑧**：`runtime` 不得依赖 `effects`。反向验证了**两种写法**——`import` 与
**只用全限定名**都会红（后者是这类断言的经典漏网，本项目在 harness 上踩过）。

**顺手清掉两处死依赖**（都是 `check-unused-deps` 抓到的）：`effects` 声明了用不到的
freeway-ioc/commons/slf4j，`abilities` 声明了 `effects` 却只在 javadoc 里提过名字。

**依赖矩阵变化**：`effects → runtime`；`assess`/`harness`/`app` 新增 `→ effects`；`runtime` 仍然零内部依赖。

### M2：`runs` 落地 —— 长活不再住在一轮里（2026-11-11）

**一句话**：`deep_diagnosis(depth=full)` 不再阻塞一轮对话；它提交一次 run 并立刻返回 runId，
结果用 `run_status` 取。这是目标结构（`docs/target-structure-2026-11-11.md`）的**第一步**，
也是唯一一条"不做就是在冒险"的形态问题。

| 层 | 落点 | 关键决定 |
|---|---|---|
| 契约 | `runtime.run`：`RunStatus` 七态 + `RunId` + `RunHandle` + `RunStore` | runtime **不认识任何具体 kind**，否则"与框架无关"不成立 |
| 实现 | `storage.db.FileRunStore`：`runtime/runs/<id>.json`，原子写 | 一条 run 一个文件；重启时 `interruptLeftovers()` 把残留改写成 `INTERRUPTED` |
| 服务 | `abilities.diagnosis.DiagnosisRunService` | 提交即返回、虚拟线程执行、终态必须带原因 |
| 工具面 | `deep_diagnosis` 的 full 分支 + 新 `run_status` | 七态措辞两两不同；**没有 run 服务时明确拒绝，不退回同步** |
| 断言 | `check-packages` ⑦ | `full(` 只许在 RunService；`abilities` 不得裸建线程/池 |

**为什么七态**（对照 cindy 的 steer 三态）：在排队 vs 在跑、自己停的 vs 环境弄死的、
没启动 vs 启动后挂了——**每一对"看起来一样"的结局，对使用者和排查者都不同**。
判据始终一条：不要把两件不同的事说成同一件。

**过程中两次自纠**（都记在正文各步里）：

1. 曾让 full 在"没有 run 服务"时**退回同步执行**，理由是"测试与离线也能跑通"——
   实质是在不变式上开口子。写断言 a 时暴露：允许同步退化，就永远写不出"full 只在一处执行"。
2. 启动钩子曾用 `store instanceof FileRunStore` 判断，而容器返回的是**接口代理**，
   判断永远 false → 钩子在跑但**静默什么都没做**（连日志都没有）。
   改法是把动作收进契约 `RunStore.interruptLeftovers(reason)`。

**没做的**：取消（要穿透 DAG 线程池 → S1b）、多只并行、SSE 事件改形状。

### 数据布局（2026-11-08）

- `StorageLayout`（决策结果）+ `DataRootProbe`（探查器）：**env 优先** → `$APP/data` → 首次初始化；删掉了 `~/.jujin8/data` 这个候选
- marker `.jujin-data-root` 记录布局版本；**版本高于当前 → 拒绝启动**
- 私有根改名：~~`.jujin8` 优先~~ **已撤案（2026-11-10）** —— 私有根名固定 `.jujin-agent`，不随版本改；只有撤案名存在时**拒绝启动**并给出 `mv` 命令（别对着空私有根重开一套账户）
- 账户 id 统一为 `local`（`AccountContext.LOCAL_ID` 唯一来源）
- 实测：`JJ_DATA` 指向 18 GB 真实数据可用；`moved=0`，一个文件没动

### A 批：止血与清理

| 项 | 内容 |
|---|---|
| A1 | `ApprovalPolicy.unattended(allowlist)`：READ/NETWORK 放行、WRITE 拒绝、**绝不产生 ASK**；`AgentTurn.withApprovals` 派生实例；`ScheduleRunner` 白名单只有 `save_report` |
| A2 | `compositeFor` 改按插件声明的 `ScoreSlot`（`pullback`/`aigu-base`/`aigu-nhb` 曾按 valueScore 排序且完全不筛） |
| A3 | `ProfileHandlers` 的 userId 兜底改为当前账户（曾是字面量 `"default"`，必然 404） |
| A4 | 删 `ModelTier*`、`StyleMatcher`、`StyleBasedStockPicker`（自 init 起无生产消费者）；修 `abilities/package-info` 包名；去 app→cli 死依赖（JLine 曾打进服务端 jar）；修 `HttpModule` 注释谎报 |
| A5 | 删 GraalJS / `run_script` 整个模块：成品 jar **54.2 → 19.1 MB** |
| A6 | 上述符号全部进 `check-retired.sh`，每条都反向验证过会拦 |

### B 批：护栏

- `FactorEngineGoldenTest`：合成 K 线 + 四期财报 → **41 个因子值快照**（覆盖 41/52；缺的由 `TechPrecomputeService` 或年报/一致预期承担）
- `RouteGuardTest`：从容器取真实路由表——条数钉死、无重复 (method,path)、白名单双向一致
- `check-deps.sh`：pom 声明与实际 import 双向比对（一上线就抓出 app 用 assess 不声明、harness 声明 abilities 零引用）
- `SessionApprovalsTest`：钉死 `/approvals` 契约（按会话隔离、缺参 400）

### D1：消掉第二套工具循环

- `ResearchManager.synthesize` 改用 `AgentLoop`，工具循环不在 HTTP 客户端里
- 删除 `LlmClient.chatWithTools` / `ToolExecutor`（约 50 行）
- 工具补上 `sensitivity`（三个联网工具此前全走默认 `READ`，等于审批闸是空的）
- 工具活动经 sink 翻成 `DiagnosisEvent` 进现有进度流
- 实测：manager `3 轮 / 4 次工具`，两次 `ask_analyst` 追问正常，诊断结论 HOLD 67%

### TUI + 人在环

- `jujin-agent-cli` 补 shade（`Main-Class: TuiMain`），此前根本没打包配置 → `java -jar` 必失败
- 审批闭环打通：`AgentLoop.Outcome` → `AgentTurn.Result` → `TurnRunner` → 会话事件带出 `approvalsAsked`；`ChatHandlers` 按会话构造 `withGrants(confirmWrites(), grants::isGranted)`
- TUI：收到挂起 → 提示工具名 → `y` → 调 `/approvals` → **自动重发**（上限 2 层）
- 实测：`add_to_watchlist` 被拦 → 用户允许 → 重发后真执行

### C1：FactorEngine 拆分

- 2158 → **307 行**；拆出 `FactorCalc` / `FactorContext` / `FactorDataLoader` / `FactorMath`
- **金样本仍绿 ⇒ 41 个因子值一个没变**，这次拆分可信

### C2：回测编排收敛

- 新增 `BacktestJobService`（quant）：提交、校验、并发闸、阈值默认值、持久化**唯一来源**
- `BacktestAbility` 与 `POST /api/backtest/run` 都委托它；删 `BacktestRuns`
- 择时阈值 `DEFAULT_TIMING_FULL/HALF/CAUTION`、`DEFAULT_CAPITAL`、`MAX_YEARS`、`MAX_CONCURRENT` 各只有一份

### C6：门控注册期打标

- `LlmGate` 不再手写 26 条模板 + 8 条硬编码例外；改为 `addLlm` 注册时打标，启动钩子 `install()` 生成匹配器
- "精确命中已注册静态路径"优先于模板匹配 ⇒ 例外表自动得出
- `LlmGateTest` 改为**从真实 HttpModule 派生**，测的是真实装配

### C5：handler 收敛（2026-11-09）

| 子项 | 结果 |
|---|---|
| `try{}` 重复 | **32 处外壳全删**（Precompute 7、MarketQuote 10、MarketData 5、BatchScores 4、BacktestRun 4、BatchRun 2） |
| 账户 id 取值 | `accounts.current().accountId()` **32 处** → `AccountStore.currentId()` |
| 市场维度 | 行情/批量/自选/K线/指标 **五类资源各一个基类**，CN/US/HK 各一行 lambda 说明"怎么取数" |

- 那层 `catch (Exception e) { ApiSupport.fail(ctx, e); }` 与全局 ErrorHandler **完全重复**
  （ApiException → 各自状态码，其余 `LOG.error` + 500），handler 本来就会把异常一路抛到它。
  `ApiSupport.fail` 随之删除并进退场断言。**后台虚拟线程里的 catch 不能删** ——
  响应早已提交，那里的异常到不了 ErrorHandler，必须就地记日志 + 发事件。
- 市场 handler 的参数语义差异**保留在各自 lambda**，没有为了整齐抹平：
  CN 的 `bars` 是天数窗口、US 是取最近 N 根、HK 要把 bars 映射成 Yahoo range、
  CN 指标的窗口参数还叫 `days`。基类只管解析参数、序列化、响应与 400 文案。
  行数 258 → 262 基本持平 —— **收益是"每类资源只有一处解析/错误码"，不是行数**。
- 新增 `RouteGuardTest.everyHandlerClassIsInstantiable`：路由注册到抽象类或无 `@Inject`
  构造器的类时测试即红（反向验证过）。注意它**不**用 `container.create()` ——
  单装 HttpModule 会因缺数据模块绑定而让所有 handler 看起来都失败。

### C3：拆装模块（2026-11-09）

| 原文件 | 拆法 |
|---|---|
| `AnalysisModule` 406 → **38 行** | `QuantWiring` / `FlowWiring` / `CapabilityWiring` / `AgentWiring` / `AnalystWiring` / `RuntimeWiring`（+ `AnalysisHealthCheck` 独立成类） |
| `DataModule` 306 → **33 行** | `StorageWiring` / `MarketWiring` / `AdapterWiring` / `DataRuntimeWiring` |

- 切法按**变更原因**，不是按行数：C4 只动 `StorageWiring`，换数据源只动 `AdapterWiring`，
  加定时采集只动 `DataRuntimeWiring`，三者互不影响。
- 跨块状态显式传递：并行 DAG 线程池由 `FlowWiring` 创建、`RuntimeWiring` 在 stop 时关闭。
- **顺序有意保留**：contribute 的注册顺序决定 Extension 默认顺序（分析师列表、能力池、
  策略插件），适配器顺序更是**降级优先级**，不能重排。
- 验证方式：拆分前先把容器里真实装配形状导出成基线（`AnalysisModule` 61 项；
  加 `DataModule` 后 98 项），每拆一步用同一份探针再导一次，**逐行 diff 两次都完全一致**。
- 新增 `ModuleAssemblyShapeTest`：钉死能力 11 / 分析师 7 / 策略 7 / 适配器 21 /
  topic 缓存 6 / 两个模块的 6 个启动钩子，并断言适配器**顺序**与关键 Bean 可解析。
  反向验证：删掉一个能力 contribute → 立刻红。
- `check-retired.sh` 的"编排点唯一性"白名单随 `bind(BacktestEngine)` 从
  `AnalysisModule.java` 搬到 `QuantWiring.java` —— 否则断言拦下的是搬家。
- 顺带修正：能力池注释写"= 10 个"，实际（含 automation）11。

### C4：存储收尾（2026-11-09）

| 子项 | 结果 |
|---|---|
| `market_context` 两处 DDL | Java 里那份是**从未执行过的死常量**（`DDL_CHUNK`/`DDL_MARKET`），删掉；schema 文件成为唯一来源 |
| `KlineStore` 的 `.bin` | 整套旧二进制读写（约 350 行）+ `filePath`/`Period.suffix`/文件锁/格式探测全部删除 —— 全是**没有调用方的私有死代码** |
| 同类的第三处（顺带） | `PrecomputedFactorStore` 也有过时内联 DDL，且 `truncateAll()` **真在用它** |

- **`market_context` 的真相**：`MarketDailyStore.jdbcUrl()` 指向的就是 `quote.db`，
  建表权在 `db/schema/quote/V100__init.sql`（`as_of TEXT`）。Java 里那对常量既不执行，
  又说着不同的话（`DATE`、数值列可空），还描述着早已改名的 `daily_chunk` —— 直接删。
- **`KlineStore` 787 → 390 行**。删的全是死代码：`queryLegacyBinary` / `upsertLegacy` /
  各 `*Legacy` 计数与日期 / 记录长度探测 / 二分 / 读满 / 写记录。`filePath` 的两个调用点
  各有正解：`DataStats` 的 `indexPath` 改为查库（新增 `countIndex`，`is_index` 列），
  `IndexKlineReimport`（迁移工具）改用 `StoragePaths.klineFile`。
- **顺带发现一个真 bug**：`PrecomputedFactorStore.truncateAll()` 把两张表 DROP 掉却
  不重建 —— 迁移账本已记过 V300，重启也不会重跑，于是 `POST /api/precompute/reset`
  之后所有因子写入都撞 `no such table: precomputed_factors`。`truncateTech()` 则按
  **过时内联 DDL** 重建（丢掉 V300 后来的 `caliber` 列）。都改成 `DELETE FROM`。
  新增 `PrecomputedFactorStoreResetTest` 两条断言：重置后表还能写、列一个不少
  （改之前先跑过，两条都是红的）。
- 新增守护：`check-retired.sh` 遍历 `db/schema/*/*.sql` 里声明的表，
  **这些表不得在 Java 里再建一次**（账户私有库的表由各 store 自建，不在此列）。
  反向验证：给 `bars` 写一份内联 DDL → 立刻红。

**`market_context` 没有改 schema，也没有迁移数据**：两份 DDL 里被执行的一直是
schema 那份，改的只是"另一份不存在了"。所以不需要数据快照。

**真实数据只读核对**（`/Users/dzb/Desktop/jujin-agent/data`，`sqlite3 -readonly`）：

| 检查 | 结果 |
|---|---|
| `market_context` 的 `sqlite_master.sql` | 正是 schema 那份（`as_of TEXT NOT NULL PRIMARY KEY`），Java 常量从未生效 |
| `market_context` 数据 | 1172 行，`typeof(as_of)=text`（`2026-11-06`） |
| `factor.db` 列 | `tech_indicators` 有 `caliber`、`precomputed_factors` 有 `factor_count`/`caliber`（旧内联 DDL 缺这些列） |
| `quote.db` 读路径 | `600519` 日线 2877 根；`000906` 指数行 4814 根（⇒ `indexPath` 仍为 true，与旧文件探测语义一致） |

<details><summary>未跑的部分</summary>
没有跑"真实数据诊断 + 回测"：诊断会真的调用外部 LLM（花钱、外发数据），
回测会写 outputs 与评分缓存。这一轮**没有改 schema、没有动数据路径**，且 966 个测试
里含金样本（41 个因子值）与管线装配，故先停在只读核对；要跑请明确说一声。
</details>

### 数据口径修复：基本面历史深度 + 回测进度分母（2026-11-09）

**双层截断**（回测日志里"缺 4 个因子，实时补算"的根因）：

| 层 | 问题 |
|---|---|
| 请求 | `FundamentalsClient` 固定 `pageSize=20`，且 CN 分支**不带排序** ⇒ 每只只落最近 20 期 |
| 解析 | `parseLicp` / `parseGmain` 又写死 `Math.min(data.size(), 20)` —— **只改一层没用** |

- 20 期 ≈ 5 年，`fin_data` 里 2021 年只有年报（Q1 41 只 / Q2 70 / Q3 59 / Q4 5025），
  于是 2022 年的 `EPS_GROWTH / REV_GROWTH / GROWTH_ACCEL` 全部为空 —— 它们要和
  "去年同一报告期"比，而那一天掉在窗口外。缺失按 NEUTRAL(50) 参与评分，不报错。
- 上游单次可取全：`pageSize=200` + `sortColumns=REPORTDATE&sortTypes=-1` ⇒ 600519
  一次拿到 104 期（2026-09-30 → 1998-12-31）。**请求数不变**，限流按请求计，耗时不变。
- 守护：`FundamentalsClientUrlTest`（页大小/排序）+ `FundamentalsParseDepthTest`（解析不截断）。

**数据已补齐（2026-11-09）**：`POST /api/data/collect?scope=fundamentals` 全市场重刷，约 90 分钟：

| 项 | 结果 |
|---|---|
| 刷新 | 成功 **5224** 只 / 上游无数据 99 / 失败 0 · `fin_data` 324,181 行 |
| 2021 季报 | Q1/Q2/Q3 由 41/70/59 行 → **4794/4915/4945** |
| 深度抽样 | `600519` 104 期（1998-12-31 → 2026-09-30） |
| 2022 因子重算 | `POST /api/precompute/factor?from=2022-01-01&to=2022-12-31`（只补 2022，其余年份原本就有） |
| 覆盖变化（2022-10-10） | EPS_GROWTH 241→**4630**、REV_GROWTH 0→**4626**、GROWTH_ACCEL 0→**3642**；PEG 2192（设计上只在正增长时计算） |

**回测基线（2022-10-01 → 2026-10-31，985 交易日，初始 100 万）**

三次数据状态的完整对照 —— 旧口径的结果都不能再用：

| 策略 | 口径 | 累计收益 | Alpha | 夏普 | 最大回撤 | 胜率 | 笔数 |
|---|---|---|---|---|---|---|---|
| **value**<br>(基准 000905 +9.66%) | 修复前 | 11.39% | 0.33% | 0.11 | 37.04% | 43.8% | 16 |
| | 仅重算 2022 | 24.46% | 3.29% | 0.25 | 29.60% | 43.8% | 16 |
| | **全区间（最终）** | **125.93%** | **20.73%** | **0.94** | **19.02%** | **68.4%** | **19** |
| **aigu**<br>(基准 000905 +9.66%) | 修复前 / 仅 2022 | 17.46% | 1.77% | 0.18 | 36.92% | 60.6% | 33 |
| | **全区间（最终）** | **-2.18%** | **-3.00%** | **-0.03** | **39.36%** | **53.1%** | **32** |
| **garp**<br>(基准 000906 +6.04%) | 仅重算 2022 | -10.25% | -4.66% | -0.21 | 28.85% | 53.1% | 49 |
| | **全区间（最终）** | **-13.37%** | **-5.53%** | **-0.26** | **34.33%** | **47.8%** | **46** |

为什么全区间重算又变了一次：`STABILITY` 取 `queryHistory(..., maxQuarters=16)` = 4 年窗口，
但回填前库里只有 20 期（2021Q4 起），2022–2025 各日实际只取到 3–10 个季度。补齐后才是
真正的 4 年样本，`STABILITY` 在**所有年份**都变了 —— 它是 value 权重最高的因子（0.15），
所以 value 变化最大；aigu 只给 0.02，却因选股/门控对分数敏感而整体翻负。

⚠️ **两条比数字更重要的结论**：
1. **策略对因子微扰极度敏感**（aigu 0.02 的权重也能把 +17% 翻成 -2%）。这类结果不能当
   "策略能力的估计"，只能当"特定数据快照下的模拟"。任何一次数据/口径变化都要重跑。
2. 基线只在**这个数据快照**下有效；`outputs/backtest/` 里旧文件保留作历史，别拿来对比。

**B1（预计算入口口径）**：`POST /api/precompute/factor` 原先只调 `precomputeAllStockFactors`
（市场上下文 + 策略因子），**不含技术指标** —— 于是"重建因子库"之后 `tech_indicators`
长期为空（真实数据实测：因子 1172 天、tech 0 行）。现在该入口走完整三步
（market-ctx → factors → tech），只算因子的方法已删除（避免再有人复用它）。
响应的事件 `kind` 由 `factor` 改为 `all`（CLI/前端都没有消费这个字段，不会破坏契约）。
独立的 `/api/precompute/tech` 仍在，用于只补技术指标。

**基线（2020-01-01 → 2026-10-31，1653 交易日）—— 2026-11-09 定稿口径**

| 策略 | 累计 | 年化 | 基准 | Alpha | 夏普 | 最大回撤 | 胜率 | 盈亏比 | 笔数 | 平均持有 |
|---|---|---|---|---|---|---|---|---|---|---|
| value（基准 000905） | **-13.67%** | -2.22% | +18.96% | -4.80% | -0.10 | 37.52% | 41.7% | 0.76 | 24 | 299.8 天 |
| aigu（基准 000905） | **-39.21%** | -7.31% | +18.96% | -9.89% | -0.42 | 61.78% | 50.9% | 0.63 | 55 | 165.1 天 |
| garp（基准 000906） | **-29.85%** | -5.26% | +2.16% | -6.42% | -0.31 | 49.79% | 51.2% | 0.87 | 84 | 137.6 天 |

年度（value）：2021 +5.6% / 2022 -12.3% / 2023 +1.3% / 2024 -0.1% / 2025 -2.2% / 2026 +1.1%
年度（aigu）：2021 -19.3% / 2022 -27.4% / 2023 -14.2% / 2024 +13.5% / 2025 -0.2% / 2026 +15.8%
年度（garp）：2021 -5.2% / 2022 -9.9% / 2023 -15.4% / 2024 +1.4% / 2025 +20.8% / 2026 -21.3%

⚠️ **起始日期不同，结果不可比 —— 而且是路径锁定，不是数据差异**
value 从 2020 起跑时，2022-10 之后那一段只做出 -3%（NAV 0.891 → 0.863）；
同样这段单独从 2022-10 起跑是 **+125.93%**。两次的交易清单几乎不重叠
（2022-10 起跑吃到 600938 两次共 +61 万；2020 起跑在同期拿的是另一批）。
原因：集中持仓 + 平均持有 200~300 天 ⇒ 早期持仓会把仓位锁住数年，
后续选股被"当时还持有什么"决定。**基线只在"策略 + 起始日 + 数据快照"三元组下成立**，
不能跨起始日比较，也不能把某一段的高收益当成策略能力。

### 稀疏源数据源摸底与估值历史回补（2026-11-09）

回测日志里"缺 4 个因子/实时补算"背后还有一层：**5 个依赖稀疏源的因子整段为空**。
逐个向上游求证的结果：

| 源 | 上游历史 | 结论 |
|---|---|---|
| 估值（PE/PB 日频，`RPT_VALUEANALYSIS_DET`） | **2018-01-02 起**；pageSize 实测可到 2000，单票一次取全（600519 共 2146 根） | ✅ **已回补** |
| 两融（`RPTA_WEB_RZRQ_GGMX`） | 2010 年起（600519 共 4014 条），单页上限 500 需翻页 | ⏸ 确认**不做**（因子权重 0，价值不大；抓法已验证可用） |
| 一致预期（`RPT_WEB_RESPREDICT`） | 接口只返回**当前 1 条快照**，无历史 | ❌ 补不了，继续保持 0 权重 |

**已做**：
- `ValuationClient.fetchDeep` 改为翻页取全历史（原来只取一页 ≈2 年，这正是 `PE_PCTL`
  样本永远不够的直接原因）。
- 解耦：`MARGIN_NET_BUY`/`MARGIN_BAL_RATIO` 原先 `if (ctx.consensusView() == null) return null;`
  —— 旧实现把两融塞在 `computeConsensus` 里的残留，两融不该依赖一致预期。
- 真实数据回补：**938.2 万行 / 5238 只 / 2018-01-02 → 2026-11-09**，失败 0（首轮 2 只超时，重跑补齐）。
  随后 2018–2026 全区间重算因子（2145 交易日 / 937.6 万行，未增删日期）。

**效果（真实交易日抽样）**：`PE_PCTL` 覆盖率 2018-07-02 99.6% / 2019-06-28 99.9% /
2023-06-30 99.4% / 2026-11-06 98.7% —— 从"整段为空"变成 2018 年中起基本全覆盖。

⚠️ **权重仍是 0，基线不受影响**：全仓只有 `PE_PCTL` 一个因子读估值缓存，
而它在 value/garp 的权重都是 `0.0`。要真正启用，按 CHANGELOG 的协议还需
"有效覆盖区间内同窗口对照实验"（历史上 PE_PCTL 启用实验的结论是：garp 明显变差，
全程的"改善"只是缺失按中性 50 稀释造成的假象）。

**B3（因子表起点前推，2026-11-09）**：因子表由 2022-01-04 前推到 **2018-01-02**
（2145 个交易日 / 937.6 万行；技术指标与 `market_context` 同步覆盖，各年天数一致）。

前置条件是补 `TradingCalendar` 的 CN 假期表：原表只编到 2021–2029，往前推会把休市日
当交易日（历史上曾因此让因子表多出 19 个垃圾日期）。补 2018–2020 共 53 天，
**来源不是手抄公告，而是 `000300` 指数 K 线反推**（这些工作日没有 bar），
并反向核对过 `bars` 表在这些日期上一条记录都没有。

实测核对：
| 检查 | 结果 |
|---|---|
| 因子日期 vs `000300` 交易日（2018–2021） | 973 / 973，**零差异** |
| 因子表里的假日日期 | **0** |
| 2018-10-08 因子覆盖 | EPS_GROWTH 3303 / REV_GROWTH 3303 / GROWTH_ACCEL 2756 / PEG 2186 / STABILITY 3315（当日 3327 只） |
| 技术指标按年 | 2018 768,662 行 / 243 天；2019 831,548 / 244；2020 893,629 / 243；2021 1,008,424 / 243 |

⚠️ 前推到 2018 后要注意**幸存者偏差**：回测宇宙取的是**当前**在册的 5323 只，
而 2018 年只有 3327 只在那时有数据；已退市股票不在宇宙内。

**B2（评分缓存指纹）**：`dataFingerprint()` 原先读 `market/kline/**`、`market/kline/adj`、
`store/fundamentals.mv.db` 的 mtime —— 这些路径在五库分家后**都不存在**，指纹恒为常量，
任何数据变化都不会让评分缓存失效。现在改为取五个公开库（quote/factor/fundamental/event/snapshot）
的 mtime；其中 `factor.db` 必须纳入，因为"重算因子但 DATA_VERSION 不变"确实会改变数值
（2026-11-09 财报深度修复就是如此）。新增 `ScoringSignalProviderTest.dataFingerprintTracksDatabaseFiles`。

**回测进度分母**：`totalDays` 曾用 `ChronoUnit.DAYS.between`（日历天），引擎却按
交易日推进 ⇒ 2022-10→2026-10 跑完仍显示 `985/1491`，看起来像没跑完。改为
`BacktestJobService.tradingDaysBetween`（与引擎逐字同源），并用 985 这个真实
`totalPeriods` 交叉验证过。

---

### A 阶段：一致性收口（2026-11-09，架构审计后的第一轮）

审计报告见 `docs/architecture-audit-2026-11-09.md`。按"影响 × 风险"先做了三件：

| # | 修复 | 关键文件 |
|---|---|---|
| A1 | **会话 seq 归会话所有**：`SessionStore` 维护每会话分配器，`SessionRecorder` 不再自己计数（同会话多 recorder 曾重号 → SSE 续传永久漏事件） | `data/session/SessionStore.java`、`SessionRecorder.java` |
| A2 | **停止原因全链路传播**：`TurnRunner.run` 增加 `failureOf`；`AgentTurn.failureReason` 是唯一的 stop→失败映射；失败写 `turn_state.error`；同步/异步/定时任务都接上；顺带修 null 文本 NPE、同步路径改为先写 user 消息 | `runtime`、`harness/loop/TurnRunner.java`、`harness/agent/AgentTurn.java`、`web/handler/ChatHandlers.java`、`scheduler/ScheduleRunner.java` |
| A3 | **单一 turn 工厂**：`TurnFactory` 收敛"策略选择 → body → 消息记录 → 失败判定"；同步/异步聊天只剩执行方式不同。轮数预算收敛到 `AgentBudget`（CHAT 12/8、MANAGER 4/8），`AgentLoop` 默认值与 manager 内循环共用 | `harness/loop/TurnFactory.java`、`runtime/AgentBudget.java` |

**A 阶段收尾（2026-11-09 补做）**
- `Tool.sensitivity()` 默认 `READ` → **`WRITE`（fail-closed）**：默认值只在"作者忘了写"时生效，
  它决定的是疏忽的后果。原本依赖默认值的只有 3 个真只读工具（list_strategies /
  get_backtest_capacity / get_profile），已显式声明 READ，其余行为不变。
  `ToolDefaultsTest` 钉住"未声明 → WRITE，且 unattended 下被拒绝"。
- `GET /api/alerts/remove` → **`DELETE /api/alerts`**（变更操作挂 GET 会被预取/爬虫误删）

**刻意保留**：`ResearchManager` 的诊断内循环仍是 assess 自己的 `AgentLoop`（依赖方向不允许它反向依赖 harness），
它消费的是同一套 runtime 契约（`AgentBudget`、`ApprovalPolicy`）；`ScheduleRunner` 的无人值守策略也保持独立
（语义不同：没人能回答 ASK）。

---

### B 阶段：数据语义（2026-11-09 起）

**B1 读失败 ≠ 没有数据**（已完成）

存储层的 read 只有两种合法结果：**有数据**，或**确实没有**（空）。第三种"读挂了"
以前被 catch 成空集合，于是下游把"库读不了"当成业务事实 —— 最严重的一条链是
复权因子读失败 → `factorAt` 兜底 1.0 → 整段历史按**未复权价**算，价格口径全错却不报错。

| 主题 | 落点 |
|---|---|
| 类型化异常 | 新增 `data/DataReadException`（带 `target`，如 `adj_factor:600519`、`bars.day:2025-01-02`） |
| 复权链 | `QuoteBars.adjFactors`、`AdjFactorStore.load`（文件模式） |
| 行情链 | `QuoteBars.queryDay`（曾返回**半张表** → 回测当成"该日无行情"） |
| 因子链 | `PrecomputedFactorStore.getAllFactorsForDate/getAllTechForDate/getFactors` |
| 载荷/板块 | `PayloadStore`（估值/两融/资金流/一致预期/新闻）、`SectorCache`（含 `signature()`：签名读不出来必须拒绝比较，返回 `""` 等于宣称"数据没变"） |
| 自检 | `StrategyPlugin.quickCheck` 把读失败报成错误项，不再说成"最新因子日无数据" |
| 测试 | `DataReadFailureTest`、`ReadFailureSignalsTest`：逐个钉"读挂了必须抛"，并保留反例（表在、没这天的行 → 仍返回空） |

**边界**：网络/上游抓取失败（`MarketDataGatewayImpl.getQuote` 等）仍是 best-effort 返回 null/空 ——
那是"取不到"而不是"存储读坏了"，两者语义不同，不在 B1 范围内。

**下一步（B2–B4）**：读取入口收敛为一个（asOf 防泄漏只在 `TopicDataResolver`）→ 删双实现
（`AdjFactorStore` 文件模式、`DbKLineAdapter`/`KlineStore`、两套 `AgentEvent`、两个 `Freshness`）
→ 账户库纳入 `db/schema` + 迁移账本、运行时 `ALTER` 归零。

**B2 asOf 默认 fail-closed**（已完成，且**修正了审计的一条判断**）

审计说"4 条读取入口"，实测后不成立：`TopicDataResolver` 是**分析主题缓存**（DataSpec/TopicCache），
`MarketDataGateway` 是**行情读端口**，`DbKLineAdapter` 是 DataFeed 的**适配器**（同一份 K 线的另一个视图），
两者不是重复；真正重复的只有复权因子文件模式（见 B3）。
把 handler 的 `repo.query(...)` 绕进 `TopicDataResolver` 只会多一层没有语义收益的转发。

真问题是**默认值**：`SourceAdapter.fetch(..., asOfDate)` 的默认实现"忽略日期、返回今天的实时数据"，
任何走 `DataFeed.collect(..., asOf)` 的回放路径都会把未来数据当历史（回测虚高且看不出来）。
- 默认改为：`asOfDate != null → 返回空`；只有真正按日期取材的适配器才覆写（现有两个覆写者行为不变）
- 测试 `AsOfFailsClosedTest`：新适配器忘了覆写只会"少一份数据"（可见）

**B3 删双实现 / 撞名分开**（已完成）

| 对象 | 判断 | 处理 |
|---|---|---|
| 复权因子文件模式 `market/kline/adj/*.jsonl` | **真重复**（两个后端两种语义，且十来个测试跑在生产不走的路径上） | 删除；`AdjFactorStore(Path)` 改为打开 `quote.db`（与生产同一张表）；`KlineStore(Path)` 单参构造让 K 线与因子共用一个 `QuoteBars` |
| `data.AgentEvent` vs `runtime.AgentEvent` | **只是撞名**（循环内部轨迹 vs 业务广播/SSE） | 前者改名 `NotifyEvent`，`ResearchManager` 里的全限定名消失 |
| `data.Freshness` vs `DataSpec.Freshness` | 词汇表不同（容忍天数 vs 缓存 TTL 档位） | **不动**：合并要给 20+ 调用点重新定义语义，风险大于收益 |

**B4 账户库纳入 schema + 迁移账本**（已完成）

- 新增 `db/schema/account/V600__init.sql`（8 张表），`AccountDatabases.forAccount` 建库即迁移并登记
  `_migrations_public`，再清理退场表
- `ScheduleStore` / `AttributionStore` / `PlaybookStore` 删光 DDL 与 `ensureColumns`；
  **全仓库 `ALTER TABLE` 归零**（`FinDataStore` 里没人调用的 `ensureColumn` 一并删除）
- 用真实账户库副本验证过升级路径：数据不动（1 条决策 + 7 条判责），账本补登 `V600`
- `AccountSchemaMigrationTest` 钉住：建库即建表即记账、重复打开幂等、旧库保留数据

---

### C 阶段：边界与契约（2026-11-09）

**C10 quant 解环**（已完成）

审计 P1-9 的四个环根因相同：**值类型和实现混在同一个包**。新增 `quant.contract`
（值类型 + 契约，不含实现），根包拆成 `factor / precompute / score`，具体策略实现从
`backtest.trade` 归位到 `strategy`。

结果（跨包依赖 16 条，**0 环**）：

```
contract → factor
backtest.trade / risk / score / precompute → contract, factor
strategy → contract, factor, score
backtest → backtest.trade, contract, factor, precompute
```

- `contract`（25 类）：Factor 之外的公共词汇 —— StockScore/ScoreSlot/StrategyDef+四个策略定义、
  StrategyParams/Position/MarketSnapshot/MarketDataAccess/UniverseFilter+DefaultFilter、
  TradingStrategy/Intent(+三个候选)/DateContext、EntryMode/ExitReason、StrategyPlugin/
  GateContext/SelfCheck*
- `factor`（13 类）：Factor/FactorMath/FactorCalc/FactorContext/FactorDataLoader/FactorEngine/
  TechPrecomputeService/SectorHeatService/评分工具
- `precompute`（1）、`score`（3）、`strategy`（13）、`backtest`（22）+ `backtest.trade`（6）

**C12 包级边界进构建**（已完成）

`scripts/check-packages.sh`（绑 `mvn verify`）：① 环检测 ② 层次方向（低层不得依赖高层）
③ contract 不得 import 实现包。已反向验证：故意加一条 `contract → strategy` 的 import，
`mvn verify` 变红并同时报出"环"与"方向反了"。三道护栏变四道。

**C13 API 契约快照**（已完成，与审计原文略有出入）

审计写的是"从路由表生成 OpenAPI，前端/CLI 用生成客户端"。生成客户端没有价值——
本项目的 handler 参数是手取的（`queryParam/pathVar`），**没有声明式请求/响应模型**，
编造 schema 比不写更糟。改成做真正能防漂移的那一半：
`OpenApiSnapshotTest` 从容器里的真实路由表渲染 `docs/openapi.json`
（path/method 排序，operationId = handler 类名），逐字比对，不一致即红。
更新用 `-Djujin.openapi.update=true`，那份 diff 就是 API 变更单。
111 个路径 / 118 个操作。已反向验证（改一条路径立刻红）。

**C11 端口化（已完成，2026-11-09 补做）**

第一版我判断"不值得做"（换存储不在路线图），用户否了 —— 理由成立：值得做的不是
"换存储"这件事本身，而是**依赖方向可断言**。现在做完了：

- 新增 `storage.port`：`KlineReadPort` / `FactorStorePort` / `MarketSnapshotPort` /
  `FundamentalPort` / `ValuationPort` / `MarginPort` / `ConsensusPort` / `AdjFactorPort`
- 行类型一并上提（它们是读契约的一部分，不是表结构细节）：
  `SnapshotRow` / `SnapshotMatrix` / `MarketContextRow` / `FactorRow` / `TechRow` /
  `MetaRow` / `ValuationRecord` / `MarginRecord` / `ConsensusRecord` / `Snapshot` /
  `FactorPoint`，以及 `KlineStore.Period` → `model.KlinePeriod`
- **quant 主源码 `import ...storage.db.*` 从 46 处（14 文件）降到 0**
- DI 加端口→实现绑定（换实现改一行）
- `check-packages.sh` 第四条：quant 再依赖 `storage.db` 直接失败（已反向验证）

**C11 已完成（2026-11-10）**：assess 也端口化收尾，quant/assess 主源码对 `storage.db` 的 import 均为 0，
`check-packages.sh` 把这条改成**阻断**（此前 assess 只统计）。新增端口：
`NewsPort` / `AnnouncementPort` / `SectorPort` / `PlaybookPort` / `AttributionPort` /
`FundamentalStorePort`，`NodeRun`/`Decision`/`RoleOpinion` 三个 record 一并上提到 `storage.port`。

**旧记录（已过时）：assess 还没端口化**（10 个文件仍读 `NewsCache`/`AnnouncementsCache`/
`SectorCache`/`PlaybookStore`/`AttributionStore`/`KlineStore`/`FinDataStore`）。
缺的是新闻/公告/板块/心法/归因这几个端口，做法与 quant 完全一样。
脚本里已经把这条统计出来（不阻断），做完把这行改成强制即可。

## 3. D 阶段：可靠性（2026-11-09）

**D14 可复现性证据**（已完成；评分缓存已于 2026-11-18 生产启用）

实时补算只改内存、不回写 H2（2026-10-15 修复，正确），代价是"这次回测的因子一部分
来自 H2、一部分来自现算"只出现在日志里。日志会滚掉，而同参数两次跑出不同收益时，
第一个要回答的正是"两次是不是补算了不同的日期"。
- `ScoringSignalProvider.diagnostics()`：补算只数 / 日期数 / 因子名
- `BacktestSerializer` 写进结果 JSON 的 `diagnostics` 与 `log.jsonl`
- `BacktestSerializerDiagnosticsTest` 钉住三种情形（有补算 / 干净一跑 / 旧调用兼容）

**D15 线程所有权**（2026-11-09 用 freeway 源码重做）

先更正一个错误结论：一度判断"关停路径整条不存在"。实测 `FreewayApp` 默认
`shutdownHook=true`，会注册 `freeway-shutdown-hook` → `AppRuntime.close()` →
`HookLifecycle.stopStarted()`（`Collections.reverse`，**按启动逆序停**）。
停的顺序：hook.stop（逆序）→ config.close → container.close（`@PreDestroy` + 单例 `AutoCloseable`）。
所以缺的不是"关停"，是**顺序声明**和**所有权**。

按所有权分两类（框架已经提供机制，不自己造）：

| 类别 | 归属 | 落地 |
|---|---|---|
| 入口组件 | `RuntimeHook.stop`（早于 container.close） | `ScheduleLoop.stop()` 接进 `agent.scheduler` 钩子；该钩子声明 `after("data.warmup","data.cache.shutdown")`，启动最晚 ⇒ 停止最早 |
| 资源组件 | 单例 `AutoCloseable`（container.close 时调） | `TurnRunner.heartbeat`、`ScheduleRunner.heartbeatExec` 各自 close |

**作业作用域（试点：回测）**：worker 体包进 `Defer.within`（`ScopedValue` 不跨线程，
必须开在 worker 里），成功收尾把通知登记为 `Defer.defer`。这修掉一个真实缺陷：
`listener.done` 抛异常会被 catch 抓到，把刚写的 DONE 覆盖成 FAILED。
资源释放仍用 `try/finally` —— 框架文档明确"失败也要执行的清理不要交给 Defer"。

**作业作用域推广**（2026-11-09 第二批）
- 两个预计算 handler 收敛到 `runJob(work, onCompleted, onFailed)`：完成通知走
  `Defer.defer`，失败通知留在 catch（作用域失败会丢弃延迟动作，失败通知反而必须发）
- 财报全市场回填 / 单股财报刷新**没动**：只有日志、没有"成功广播"，套作用域没有可得收益

**日志落点**（同批发现的线上缺陷）
`freeway-logging.properties` 里是相对路径，而绝对路径是在 `main()` 里设的 ——
JUL 配置在**类初始化**（第一次取 logger）时就已读完，于是日志一直跟着**当前工作目录**跑
（仓库根有 logs/，私有根那份停在旧时间）。修法：路径设置挪进静态块（早于 LOG 字段）
并顺手建目录；删掉手工挂 handler 的兜底，改用 `LogBootstrap.applyNamedFileLoggers()`。
用**子进程探针**验证两种情形（JUL 配置一个进程只读一次）。

**还剩**：常驻循环的心跳仍是"一个线程服务所有会话"；`ScopedCache`/`THREAD` scope
尚未用于每作业资源（当前没有这类资源需要托管）。

**D15 后半（`ExecutorRegistry` 统一 43 处线程池）—— 评估后不做（2026-11-10）**

做了盘点再决定，结论是不值得。逐处看下来已无不设主的池：

- 长生命周期、需要显式关停的两个（`TurnRunner.heartbeat`、`ScheduleRunner.heartbeatExec`）
  已经是单例 `AutoCloseable`，由 container.close 收，**归属清楚**；
- 其余全是**方法内 `try (var pool = Executors.newFixedThreadPool(n))` 的批量并行**
  （K 线补算、因子回测、批量诊断）——出了方法就关，生命周期短于任何注册表能表达的粒度，
  套一层 `ExecutorRegistry` 只增加一层间接；
- 剩下几个是 `Thread.ofVirtual()` / daemon 短任务，随进程结束，本来就没有关停点。

要真做，收益只是"名字集中"；代价是 40+ 处调用点改动、并发语义（拒绝策略、队列长度、
有序性）在搬动中极易走样，而当前**没有任何实际故障**。**记录在此，不作为待办。**

仍留待做的只有一件：`ScoringSignalProvider` 的两条评分路径合并（不属 D15）。

---

### 对照 solon-ai / soloncode 的吸收（2026-11-09）

两个参考实现（`~/Projects/solon-ai`、soloncode）已在本地，逐条对照后：

**已修的两处真实缺陷**
- **会话级并发闸**：同步聊天入口此前无守卫（`AsyncTurns` 只挡异步），两个并发
  `POST /api/chat` 会同时跑同一会话（`Sessions.main()` 是固定 id，任何两个客户端都撞）。
  闸挪进 `TurnRunner`，抢不到直接返回结构化 `BUSY` → HTTP 409；代数校验保证
  迟到的旧轮不覆盖新轮的状态。
- **工具输出尺寸上限**：只有单轮工具**个数**上限，没有单条结果尺寸上限。
  `AgentLoop.MAX_TOOL_RESULT_CHARS = 8000`，超限截断 + 自描述标记。

**事件契约（已完成，2026-11-09）**
- `SessionEventType`：类型名/分组/阶段一次绑定（原先是 `typeOf` 里的一串 `case -> "字符串"`）
- `EventGroup`：LIFECYCLE/STEP/TOOL/TEXT/PROGRESS，未知类型归 PROGRESS（进度名是开放集合）
- `SessionEventNormalizer`：报五类不自洽（工具开了没关 / 关了没开 / 一轮两个 finished /
  增量落在轮外 / 序号不递增）；`SessionStore.violations()` 是只读诊断入口
- 线上格式**一字未变**；`TurnRunnerEventFlowTest` 真跑一轮要求零违规

**跨轮记忆（已完成，2026-11-09）**
- `TurnRunner` 进入本轮时快照历史（只取 `message` 事件，工具调用/结果不回放），
  经 `Context#history()` 给到 `AgentTurn` → `AgentLoop.run(..., history, input)`
- 预算 `agent.history.max-chars`（默认 24000，超了从旧到新丢，至少留最后一条）
- 开关 `agent.history.enabled`（默认开，关掉即回到旧行为）
- 去重按**文本相等**：TurnFactory 预先写入的本轮 user 消息不会被发两遍
- 压缩：**P0 轮内压缩 + P1 跨轮摘要均已完成**（见下）

**输入模型（已完成 1→3，2026-11-10）**
- `RejectReason{BUSY, NOT_DEFERRABLE}`：定时任务等程序轮次不排队（有自己的重试节奏）
- `TurnQueue`：每会话有界队列（上限 8），忙时入队而非丢弃；**跑完一轮的同一线程**
  继续取队头（不另加调度器），抢闸失败放回队首保序
- `Stop` → **暂停队列**（不清空、不自动续跑）；`POST /api/sessions/{id}/continue`
  显式继续才恢复；新消息不解除暂停
- 排队的 user 消息在**轮到时**才写（提前写会重复、且时间线错序）
- 未做：STEER（边跑边补充）；**队列持久化已完成**（见"排队输入跨重启"）

**事件流保留（已完成，2026-11-10）**

问题：`events.jsonl` 只增不减，而读事件流是**整文件加载**。流式增量逐 token 落盘，
一轮几百条、内容又被同一轮结束时的 `message` 完全覆盖 —— 长会话几十 MB，SSE 重放和
每轮取历史都要全量解析。压缩（丢旧消息）也没法只靠"删"：一旦删到语义事件，
客户端手里的旧 `after=seq` 就接不上了。

做法（`SessionStore.compactIfNeeded`，每轮 `TurnRunner` 收尾时调，失败不影响这一轮）：

| 决定 | 理由 |
|---|---|
| **只删 `model_delta`** | 唯一可再生的一类：内容已被本轮 `message` 覆盖，而 `message` 留着 |
| 语义事件（`message`/`turn_state`/`tool_*`）与未知进度类型**一条不动** | 删了就会在 `after` 上留缺口，等于把"没有缺口"这个前提打掉 |
| 阈值 2 MB，未到就**不重写** | 每轮都重写整个文件比问题本身更贵 |
| 先写 `.compact` 再 `ATOMIC_MOVE` | 中途崩了不能留半个事件流 |
| 删后清 `seenSeq` 缓存 | 否则被删掉的 seq 号下次复用会被误判成重复丢弃 |
| 无增量可删时只 WARN | 语义事件本身就撑到 2 MB 是异常信号（需要归档），不该静默跳过 |

**序号允许有缺口**：`seq` 只保证递增，不保证连续；客户端按 `seq > after` 过滤，
压缩前后都接得上，所以**不需要缺口协议**。
`SessionCompactionTest` 三例钉住：只删增量、压缩后仍能追加、小会话不重写。
已反向验证（把过滤器反过来 → 立刻红）。

**两段式事件出口（已完成，2026-11-10）**

问题：`finished` 由 `AgentLoop` 里**三条 return 各补一句** `emit(...)`。这种写法两个方向都会坏，
而且**都不报错**：

- **漏发** —— 异常从三条 return 之外穿出去（工具抛 `Error`、`registry.specs()` 失败、取字段 NPE），
  事件流就是 `turn_started` 之后什么都没有。按 `finished` 收摊的客户端**永远等下去**，
  服务端日志一切正常。
- **重发** —— 多一条 early return 就多一次 `finished`，客户端按第一个收摊，后面的正文全丢。

根子是**"这一轮结束了"没有单一归属**。所以把它变成对象：

| 层 | 谁 | 落点 |
|---|---|---|
| 会话级 | 受理 / 忙时拒绝 / 排队 / 暂停 | `TurnRunner` + `TurnQueue`（早就收口，**没有重建**） |
| 轮次级 | 一整轮的事件，最后一件事是 `finished` | **`RunSink`**（新） |

- `RunSink` 内部只有一个 `AtomicBoolean`：`emit` 遇到 `Finished` 走 `finish()`，
  第二次必然被挡下（**丢弃 + WARN**，不抛 —— 它跑在执行路径上，抛等于把"已经报过"变成又一个失败）
- `AgentLoop.run` 的 `finally` 调 `ensureClosed(ABORTED, …)`：正常路径早就发过了，
  走到这里还开着就说明异常穿了出去，必须补一条
- 计数用一个小 holder 带出循环，兜底那条能说清"跑了几轮、调了几次工具"，不报 0 糊过去
- 新增 `StopReason.ABORTED`：被掀翻**不等于** `MODEL_DONE`（客户端会显示"做完了"），
  也不等于 `MODEL_ERROR`（指向错的排查方向）
- `SessionEventNormalizer` 新增 `MISSING_FINISHED`：开了轮没收到 `finished` 就是违规
  —— 把"恰好一次"变成可断言的，而不只靠代码写好

**漏发判定要延迟**：真实顺序是 `finished` 在前、`turn_state` 在后，但两个线程各写各的，
卡死顺序会把正常收尾误报成漏发。所以收到终态 `turn_state` 时先挂起（`pendingMissing`），
**等下一轮开始或流结束**还没有 `finished` 才算漏。没开过循环的轮（`NO_TOOLS`/`NO_MODEL`
提前返回，压根没有 `turn_started`）不算漏发。

验证：`RunSinkTest` 6 例（恰好一次 / 并发收尾 / 兜底 / 下游故障不外溢）、
`AgentLoopFinishedOnceTest` 6 例（正常 / 模型 Exception / 模型 `Error` / 工具 `Error` /
触顶 / 观察者故障）、规整器 +5 例。两处各做反向验证（去掉兜底 → 2 红；去掉去重 → 5 红）。
`TurnRunnerEventFlowTest` 的真跑流（成功/失败/挂起）在加入 `MISSING_FINISHED` 后仍零违规。

**未做**：按 Stop 让在飞的一轮以 `ABORTED` 收尾。现在 Stop 只暂停队列、置取消标记，
`AgentLoop` 不在轮间查它 —— 要在循环里加协作式中断点（并且没法打断在飞的那次模型调用），
语义比这个出口本身复杂，单列。

**排队输入跨重启（已完成，2026-11-10）**

队列原来只在内存里。重启（升级、崩溃、休眠后被回收）之后，用户排在那儿的几条消息
无声消失 —— 而用户看到的现象是"我明明发了"。丢掉的不是缓存，是**别人说出口的话**。

| 决定 | 理由 |
|---|---|
| 每会话 `queue.json`，**整体替换** | 最多 8 条，一条条追加只会制造"写到一半进程挂了"的中间态 |
| 先写 `.tmp` 再 `ATOMIC_MOVE` | 半个队列比没有队列更糟（恢复出半截顺序） |
| 每次变更都落盘（含 `poll`） | 只落 offer 不落 poll，重启后已经跑过的消息会再跑一遍 —— 又一次模型调用、又一次副作用 |
| 空队列**删文件** | 留着空快照会让启动扫描把每个历史会话都读一遍；只剩暂停位还会让会话列表永远显示"队列暂停" |
| **恢复即暂停**，不自动开跑 | 跑起来要花模型钱、可能有外部副作用（存报告、建定时任务），而重启中间隔了多久没人知道 |
| 按目录扫 `accounts/*/sessions/*/queue.json` | 用户的输入不该因为某个账户不在当前配置里就被丢掉 |
| 坏文件按空队列处理 | 队列可丢，服务不可停 |

**看得见才算恢复**：`GET /api/sessions` 每项加了 `queued` / `queuePaused`。
暂停只有 `/continue` 能解除，用户不知道有东西在等就永远不会去点 —— 那和丢掉没区别
（`queuePaused` 在 `queued==0` 时报 false：那只是上次按过停止留下的位，对界面没意义）。

装配：`TurnQueue` 加 `@Inject TurnQueue(SessionStore)`（生产落盘）、保留无参构造（纯内存）、
`QueueRecovery` 挂在 `agent.queue.recovery` 钩子上（`after("data.warmup")`，早于调度器
—— 调度器一起跑就有人提交轮次，那时队列还没捡回来）。

验证：`SessionQueueTest` 6 例（顺序 / 空则删 / 跨账户扫描 / 坏文件 / 无文件）、
`TurnQueuePersistenceTest` 11 例（四种变更都落盘 / 恢复强制暂停 / 上限截断 /
落盘失败不致命 / 真存储跨"重启"）、`SessionRoutesTest` +2 例。反向验证：去掉 poll 落盘 +
去掉恢复暂停 + 去掉空队列保护 → 6 红。

**真机验证**（不是只跑单测）：预置 `queue.json` 两条 → 启动 →
`/api/sessions` 报 `queued=2, queuePaused=true` → `POST /continue` →
事件流里两条 user 消息按 FIFO 写入（seq 4 / 81）→ 队列归零、`queue.json` 被删。
（更正：当时想用无效 key 让模型直接失败以省 token，但 `LLM_API_KEY` 环境变量压不过
`config.json`，那两条实际打到了真实模型 —— 见"按停止……"那段末尾的发现。）

**未做**：STEER（边跑边补充）；队列上限 8 条仍然只是内存里的拒绝阈值，没做"过期自动丢弃"。

**按停止让在飞的一轮以 ABORTED 收尾（已完成，2026-11-10）**

此前 `Stop` 只做两件事：置取消标记 + 暂停队列。而**循环根本不看这个标记** ——
只有会轮询 `AbilityContext.cancelled()` 的长任务工具有效。于是按了停止之后，
模型仍然把活干完，最后以 `MODEL_DONE` 收尾：客户端显示"做完了"，而用户明明按了停止。

**为什么是协作式探针，不是中断线程**：模型调用和工具调用都在等外部 IO，打断线程会让
"这次调用到底做没做"变成查不清的问题 —— 而工具是写盘、存报告、下单的。所以只在
**轮与轮之间、工具与工具之间**检查，那两个点上半件事都没开始。

| 检查点 | 行为 |
|---|---|
| 每轮开头（`model.next` 之前） | 停止 → 不发 `turn_started`，直接 `finished(ABORTED)` |
| 每批工具逐个之前 | 停止 → 正在跑的不打断，**后面的不再开**（连 `tool_started` 都不发） |
| 模型调用抛异常时 | 若已停止 → 记 `ABORTED`，不记 `MODEL_ERROR`（排查方向完全不同） |
| 模型调用返回后 | 停止 → 不消费这次响应，直接 `ABORTED`，不能变成 `MODEL_DONE` |
| 最后一批工具之后 | 停止 → `ABORTED`，避免恰好触顶时被 `MAX_TURNS` 盖掉 |
| 在飞的模型调用 | **打断不了**，只能等它返回/超时（受限于阻塞 IO，已记录） |

配套语义：
- `AgentTurn.failureReason`：`ABORTED -> null` —— **主动停止不是故障**，
  `turn_state` 收成 `IDLE` 而不是 `FAILED`（否则"我停的"和"它挂了"在列表里长得一样）
- `TurnRunner.Result` / `TurnFactory.TurnOutcome` 带 `aborted`；`/api/chat` 回 `aborted`
- 被停止的轮次**不写 assistant 消息**：半截文本进了历史，下一轮模型会当成已经说完的话往下接
- 停止标记在 `finally` 里读、随后清掉，不会漏到下一轮

验证：`AgentLoopCancelTest` 8 例（首轮前停 / 轮间停 / 工具批中停 / 停在报错时优先 /
模型返回后停 / 最后工具触顶停 / 无探针不变 / 停止流仍自洽）、`AgentTurnCancelTest` 4 例（**接线**：工具里翻标记 → 循环
下一轮不再问模型）、`TurnRunnerLifecycleTest` +3 例（IDLE 而非 FAILED / 不误标 / 标记不串轮）。
反向验证：移除三处检查 → 4 红；断开 `AgentTurn` 接线 → 1 红。

**真机验证**：真实模型，发一句要求调工具的请求，1 秒后 `POST /interrupt`。
事件流：`turn_started → model_responded(要求 1 个工具) → finished(ABORTED, turns=1) → turn_state IDLE`，
**没有 tool_started**（工具一个都没开），会话随后照常可用。

**顺带发现（未修）**：`LLM_BASE_URL` 用**环境变量**给不生效，用 `-DLLM_BASE_URL=...`
生效（同一进程、`ps -E` 确认环境变量在）。同一次实验里 `LLM_API_KEY=sk-fake` 也没能
压过 `config.json` 里的真 key。现象确定，机制未查（疑在 framework 的 env provider 与
`TIER_CONFIG_JSON(25)` 的优先级之间）。**要接本地模型/代理上游时请用 `-D` 或 config.json。**

**配置优先级：命令行 > 环境变量 > 配置文件（2026-11-10）**

起因是排查"`LLM_BASE_URL` 环境变量不生效"。结论：**不是 freeway 的 bug**，
是 app 自己的补全层把顺序摆反了，外加白名单漏键。

freeway 侧是按设计做的（`SymbolProvider` javadoc：
"Environment variables reach the chain only through the declared prefix mapping —
there is no raw-env fallback tier"）。默认前缀 `FREEWAY_`，且 `ConfigCascade.convertEnvKey`
会小写 + `_`→`.`，所以 `LLM_BASE_URL` 根本进不了 env 层，`FREEWAY_LLM_BASE_URL`
也会变成 `freeway.llm.base.url`，对不上符号名。

jujin-agent 的补全层本来是为了补这个缺口，但：

| 缺陷 | 后果 |
|---|---|
| `TIER_KEY_COMPLETION = 28`，排在 `TIER_CONFIG_JSON(25)` **之后** | **配置文件压过环境变量** —— 反了。运维改 env 不生效，且无任何提示 |
| 靠 `if (json.containsKey(key)) continue` 手动保证文件优先 | 与新顺序相反；顺序该由 order 决定，不该由一行短路决定 |
| 白名单只有 `LLM_API_KEY`/`INFOWAY_API_KEY`/`NOTIFY_WEBHOOK_URL` | `LLM_BASE_URL`/`LLM_FAST_MODEL`/`LLM_DEEP_MODEL`/`LLM_BACKUP_URL` 静默丢弃 |
| 同一个键两套答案 | `ConfigBootstrap.resolve` 是 env 赢，`AgentConfigLoader` 是文件赢 —— 谁先被问谁说了算 |

改法（全部对齐通行惯例 —— Spring Boot / git / AWS CLI / pip 同一顺序）：

- `TIER_KEY_COMPLETION: 28 → 12`（夹在框架 `TIER_ENV(10)` 与所有文件层之间）
- 删掉 `containsKey` 短路，先后由 order 决定
- 白名单 → **前缀** `LLM_` / `INFOWAY_`，另显式保留 `NOTIFY_WEBHOOK_URL`
  （历史支持，按前缀收会丢）；候选键集合取「已声明的 ∪ env 里设了的 ∪ `-D` 里设了的」
  —— 否则新加一个还没被代码声明的 `LLM_XXX` 会再次静默失效
- **来源日志**：启动时对上述键打 `[config] LLM_API_KEY ← 环境变量`（只打键名与层名，绝不打值）。
  `EnvCascade` 新增 `hit()` 返回「值 + 层」，层名与 `resolve` 同源，不会漂移

真机四组（`user.home` 指向临时目录，config.json 里放一个假 key）：

| 配置 | 实际生效层 |
|---|---|
| 只有 `config.json` | `config.json` |
| + `LLM_API_KEY` 环境变量 | `环境变量` |
| + 再加 `-DLLM_API_KEY` | `-D 系统属性` |
| 只有 `LLM_BASE_URL` 环境变量（假上游验证） | 请求真的打到了假上游 —— 这条在修之前是打不通的 |

验证：`AgentConfigLoaderTest` +4 例（env 赢文件 / 文件兜底 / 前缀规则 / 顺序夹在 env 与
文件之间）、`EnvCascadeTest` 4 例（顺序 / 层名 / 空串不算命中 / resolve 与 hit 一致）。
反向验证：把 order 调回 28 并恢复短路 → 2 红。

**行为变更（已确认，2026-11-10）**：`config.json` 和环境变量都有值时，现在 **env 赢**
（此前是文件赢）。方向按惯例保留，不做"文件优先"的局部例外 —— 需要换掉某台机器的
某个值时，正确做法是改那台机器的环境变量（或 `-D`），而不是指望文件压过它。

**注意**：`FREEWAY_LLM_BASE_URL` 这类带前缀的写法仍对不上（归一化会变成
`freeway.llm.base.url`）；补全层做了一层别名桥，把两种拼法都试过，所以它能用了。

**运行中插话 STEER（已完成，2026-11-10）**

方案评审见 `docs/steer-design-2026-11-10.md`。落地按评审结论：**Enter 仍是排队，
Shift+Enter 才是插话**（插话会改变本轮上下文，和"再说一句"的风险不同，值得显式表达）。
老终端分不出这两个键，`/steer 内容` 是兜底入口。

| 件 | 落点 |
|---|---|
| 投递 | `POST /api/sessions/{id}/steer` → `mode` ∈ `steered` / `queued` / `turn` |
| 邮箱 | `SteerMailbox`：每会话 5 条、单条 4096 字符、满了由调用方转排队（不丢） |
| 注入 | `AgentLoop` 每轮顶部、`model.next` 之前 drain → 追加进 transcript（带 `[用户实时补充]` 前缀） |
| 生效 | `steer_applied`（由循环发，带 turn 与 steerId） |
| 收尾 | 本轮结束/被停止 → 残留**转进 `TurnQueue`** + `steer_queued(reason)`；队列也满 → `steer_dropped` |

**判定都在 `TurnRunner` 的会话闸内一次完成**：空闲 → 当成普通一轮（用户要的是这句被执行，
不是一个"你没赶上"）；运行中 → 进邮箱；邮箱满 → 转排队。客户端不需要为竞态做判断。

**注入点为什么是"每轮顶部"**：那是唯一"半个动作都没开始"的位置；上一批工具结果已全部进
transcript，所以不存在 user 消息插进 `tool_use`/`tool_result` 之间把配对打坏的形态
（solon-ai 为此专门写了守卫，我们的注入点天然满足）。首轮也不需要它的"首轮不注入"守卫 ——
插话是本轮跑起来之后才产生的。

**写不写 message 事件**（与排队相反的那条）：投递成功就写。插话发生在当下，而且进程崩了
这句话也还在记录里。转队列后执行时**不重写**（`Item.messageWritten` 标记，随 `queue.json` 持久化）——
这条真机当场抓到了缺陷：第一版漏了标记，同一句话在时间线上出现了两次（seq 643 / 793）。

**顺带修掉一个既有缺陷**：流式期间按键根本收不到。JLine 只在 `readLine()` 期间开 raw 模式，
而流式这一段不在里面 —— 终端是规范+回显模式，打的字被 tty 回显却进不了输入缓冲
（所以"流式中打字排队"其实一直没生效，只是回车后那行被当成下一条消息）。
现在流式窗口显式 `enterRawMode()`，结束 `setAttributes(prev)` 恢复。

验证：`AgentLoopSteerTest` 5 例（注入位置/多条顺序/停止优先/流自洽/无补充不变）、
`SteerMailboxTest` 6 例、`TurnFactorySteerTest` 6 例（空闲→turn、超长/空拒绝、转队列、
队列满 dropped、不重复写）、`TuiSteerKeyTest` 2 例（只认两种 Shift+Enter 序列，方向键不能误判）。
反向验证：去掉注入 → 2 红；丢弃残留 → 2 红；去掉 `messageWritten` 判断 → 1 红。

**真机验证**：
- HTTP：运行中投递 → `steered` + `steer_applied 于第 2 轮`，模型**确实照补充回答了**
  （"请只用一句话" → 29 字）；空闲投递 → `mode=turn` 并作为新一轮跑完；超长 → 400。
- TUI（tmux + `TERM=xterm-256color`）：流式中打字出现 `📥 排队输入：…`，Shift+Enter →
  `↩ 已补充到本轮`；若这一轮已到收尾，事件流给出 `steer_queued(RUN_ENDED)` 并转入队列。

**未做**：撤销待生效插话（solon-ai 有 `cancelOnRun`）；插话进压缩后的上下文（压缩本身还没做）。

**上下文压缩 P0（已完成，2026-11-10）**

方案见 `docs/context-compression-2026-11-10.md`。只做轮内（唯一真的会爆的一处）：
一轮最多 12 轮 × 8 次工具 × 8000 字符 ≈ 77 万字符，而此前**只有单条上限、没有总量上限**。

- `ContextCompressor`：纯函数、不调模型，三档降级（折叠工具结果 → 折组 → 丢单条组），
  确定性（同输入同输出）
- 注入点在每轮顶部、`model.next` 之前，**先压缩再注入插话**（用户刚补充的必须完整保留）
- **预算 = min(配置, 窗口 × 0.6 − 输出预留 − 系统提示)**：窗口只做硬上限，
  主线是成本/质量 —— 每轮都重发整个 transcript，预算翻六倍等于成本翻六倍
- **模型能力声明**：`AgentModel`/`LlmClient` 加 `contextWindowTokens()`，
  由 `LLM_FAST_CONTEXT_WINDOW` / `LLM_DEEP_CONTEXT_WINDOW` 配置（默认 0 → 按 128k 兜底）
- 压不下来 → `StopReason.CONTEXT_OVERFLOW` + 失败态；缺了关键数字的结论比没有结论更危险

真机撞出来的两处修正（都已写进方案文档 §11）：保护段起点不能取"最后一条 user 消息"
（它在 transcript 前部，会把可压缩部分全罩住 → 压缩永不生效）；预算偏小时保护段自己会
超预算 → 允许**折叠**保护段里的工具结果（折不是丢）。

验证：`ContextCompressorTest` 8 例、`AgentLoopContextTest` 5 例；反向验证"折组"→ 2 红。
真机：预算压到 3000，第 4 轮 3914 → 2323 字符、折叠 2 条工具结果，本轮照常出结论。

**上下文压缩 P1：跨轮摘要（已完成，2026-11-10）**

方案 §4/§12。把"超预算就从旧到新丢"换成"**先摘要，摘不了才丢**"，并照 cindy / solon
的实践对齐三处：

- **滚动合并**：新摘要以旧摘要为输入（摘要链不能断）
- **滞后带**：新增要丢的内容 < 6000 字符就这轮先原样发（略超预算），不为几百字再调一次模型
   —— solon 的 `messageTriggerFactor` 注释就是为"临界点反复抖动"写的
- **失败绝不丢旧摘要**：保留 + `degraded:true` + 退回丢旧

提示词按我们的场景重写（`ContextDigest`）：数字/日期/标的代码逐字照抄、用户原始需求
原样摘录、结论与风险必须留、≤400 字。solon 保的是"文件路径、函数名"—— 场景不同不能照搬。

`context_digest {coversUpTo, text, degraded, droppedChars}` 落进会话流，重启后仍有效。
生成走**快档模型**（摘要是压缩不是推理），失败返回 null 由上层降级。

验证：`ContextDigestTest` 7 例（提示词四条要求 / 合并旧摘要 / 空与"无显著进度"算失败 /
超长按句截断 / 事件登记）、`ConversationDigestTest` 6 例（摘要代替丢 / 滚动 / 失败保留旧摘要 /
异常降级 / 滞后带 / 无摘要口退回丢旧）。反向验证：丢旧摘要 + 去掉滞后带 → 2 红。

**真机**：预置 24 条消息（12655 字符，开头埋"600519 / 1444.99 / 30%"），历史预算 4000。
首次请求即触发摘要（`coversUpTo=15`、丢弃 6700 字符 → 209 字摘要），摘要里数字一个没丢，
回答仍是"成本价 1444.99 元、标的 600519、仓位 30%"。

**上下文压缩离线评测（已完成，2026-11-10）**

`ContextRecallEvalTest`：12 条语料（按真实会话形状构造，事实由我们指定、可复现不含隐私），
断言"压缩之后关键数字还在"。Tier A（P0，确定性）进 `verify`；Tier B（P1 摘要）要模型，手动开。

**基线：Tier A 15/15，Tier B（真模型）6/6**（2026-11-10 当天从 9/12 修到全绿）。

三个缺口同一根因：**丢内容时没把里面的事实抄下来**。新增 `KeyFacts`（按形状抽日期/代码/
百分比/小数/大整数），三处调用：折叠时抽中段要点、折组那行带要点、第 3 档改成
"换成 `[已压缩第 N 条起；要点：…]` 一行"而不是整段消失。

修的过程中撞两个坑：①第 3 档原地替换 → 抽取结果不变 → **循环退不出去**（跑满 400 秒被杀），
加了已压缩标记判定 + `guard = size+1` 硬保险（这循环在请求路径上，卡死一次就是一次会话挂起）；
② `30%` 抽不到，原正则只认带小数的百分比。

反向验证：把折叠改成首尾也丢 → 通过 12/15、"新增失败 5"报红。
Tier B 只测事实在 user/assistant 正文里的用例（工具结果不进历史，是设计）。

**局限**：本机只有一条真实会话（35 条消息 / 1125 字符），凑不出真实长会话集；
语料是合成的，等真实数据积累起来替换 fixture 即可，评测代码不用改。

**心跳分两层：工具时限 + 进展看门狗（已完成，2026-11-10）**

问题：心跳只能回答"进程还活着"。一个卡在工具里的轮次照样有心跳，界面上永远转圈，
服务端日志一切正常 —— 这是最难排查的一类故障。参照 cindy 的规则：
**传输层心跳不得当作进展**，`text`/`thinking` 只有含实质文字才算。

| 项 | 落点 |
|---|---|
| 工具调用时限 | `ToolPolicy`（`agent.tool.timeout-ms`，默认 120s）。虚线程 + `Future.get`，超时**按工具失败回灌**给模型（带"缩小范围/换更轻的工具"），不上抛 |
| 进展心跳 | `SessionEventType.isProgressSignal(type,data)`：离散事实算；`model_delta` 只在**含非空白正文**时算；旁支事件不算。规则的唯一落点是 `SessionStore.append`（所有事件都经过它） |
| 零事件看门狗 | 心跳线程每 15s 顺带检查 `idleMs`，超过 `agent.turn.stall-ms`（默认 300s）推一条 `turn_stalled`（每段卡住只推一次，恢复后重新武装） |
| 对外可见 | `GET /api/sessions` 加 `idleMs` / `stalled`（与看门狗**同一个配置键**）；TUI 打印 `⚠ 已经 N 秒没有任何进展` |

**真机验证**：上游故意慢 45 秒，看门狗阈值压到 5 秒 →
`turn_stalled idleSeconds=14`（第一次心跳检查时触发），列表 `stalled: true`、`idleMs: 20012`。
工具时限压到 1ms → 5 次工具 4 次超时，**28 秒这一轮就结束了**，模型自己得出结论
"取数环境整体无响应，不是单个接口的问题 —— 我不会凭印象给你编一个价格"。

**真机抓到一个单测抓不到的缺陷**：给 `ListSessions` 加 `@Symbol` 参数时我多写了一个 `@Inject`，
容器启动直接失败（`Cannot combine service injection and @Symbol`）。单测是直接 `new` 的，
永远不会走 DI；只有真机启动才暴露。**这类改动必须启动一次服务**。

验证：`ToolTimeoutTest` 5 例、`SessionProgressTest` 5 例、`TurnStallWatchdogTest` 4 例。
反向验证：去掉工具时限 → 测试跑满 30 秒才红（复现线上"工具卡住 = 整轮挂住"）；
把进展规则放宽成"任何事件都算" → 3 红。

**HITL 挂起过期（同批，2026-11-10）**

cindy 的规则是"阻塞等待也不能暂停看门狗"。我们的 `AWAITING_USER` 是**轮次终态**（循环已结束），
所以看门狗不适用；缺的是"待确认放太久"的提示：

- `SessionStore.awaitingSinceMs`：从**最后一条 `turn_state`** 推出"从什么时候开始在等"，
  不需要额外字段 —— 事件流本身就是唯一事实
- 新一轮开始时，若上一轮是 AWAITING_USER 且已等超过 `agent.turn.approval-ttl-ms`
  （默认 10 分钟）→ 推 `approval_expired {ageMs, ageSeconds, hint}`
- `GET /api/sessions` 加 `awaitingMs`（等待时长），界面可据此把卡片标旧
- **不自动取消**：用户可能真的在忙，等了十分钟不代表他不要了

为什么在"新一轮开始"这一刻提示而不是单起定时器：这是我们唯一自然的交互点；
扫全库还要枚举账户，成本远大于收益。

真机验证（TTL 压到 3 秒）：`add_to_watchlist` + `hitl:true` → 停在 `AWAITING_USER`，
列表 `awaitingMs=790`；5 秒后发新消息 → `approval_expired ageSeconds=5`，
hint 是"价格/数据可能已经变化 —— 需要就重新发起"。

**未做**：cindy 在看门狗触发后会**自动续跑**（只发 CONTINUE、绝不重放原 prompt）。
我们不跟 —— 我们的工具带副作用（存报告、建定时任务），自动续一轮等于再执行一次。
所以只标记 + 提示用户（`/stop` 或重发），由人决定。

**下一步候选（按价值）**
1. ~~会话跨轮记忆~~ ✅ 已完成（见下）；上下文压缩仍待做
2. ~~事件契约分组 + 规整器~~ ✅ 已完成（见下）
3. ~~两段式事件出口（HostSink/RunSink + "finished 恰好一次"）~~ ✅ 已完成（见下）
4. ~~断线重放缺口检测~~ ✅ 已完成：保留策略只删 `model_delta`，语义事件不删 ⇒ 不存在缺口
5. ~~启动恢复~~ ✅ 已完成：`RUNNING→INTERRUPTED` 派生 + 队列跨重启持久化（见下）
6. ~~输入 busy 策略：QUEUE / REJECT / STEER~~ ✅ 全落地（STEER 见"运行中插话"段）

**待办（明确的 TODO，不是候选）**

- [x] **调度器的"触发"与"任务定义"分开**（2026-11-11 完成，见「调度器：触发与任务定义分开」）
  - 现状：`app/scheduler/ScheduledTasks` 里六个任务（collect / weeklyCollect / batch / reflect /
    cleanup）都是 `static void xxx(Container c)` —— 定义与触发同住 app，且必须靠整个容器才能跑。
  - 目标（目标结构 S6 的正文）：触发留在 app，任务定义随所属域走 ——
    诊断复盘 → `judgment`，采集 → `market`。
  - 触发条件：出现第二个入口需要跑同一批任务时（CLI 子命令、或独立 worker）。
  - 做法：域内提供 `XxxTask`（`@Inject` 依赖，方法无参），`ScheduledTasks` 只负责
    `c.get(XxxTask.class).run()` 与进度/日志。断言：`ScheduledTasks` 不得再 import 域服务的具体类。

- [x] **把三处账户串味分区到 `accounts/<id>/`**（2026-11-11 完成，见「账户串味收口」）
  - 对象：`store/diagnosis/memory`（完全无账户）、`store/diagnosis/history` + `index`
    （写入带 accountId、读取不带）、`store/alerts.json`（单一全局文件，`AlertService` 不接触 accountId）。
  - 为什么没在本轮做：分区要配**磁盘迁移 + 兼容读**（旧文件还在，回滚要能读回来），
    与 S5 的"只做归属账本、不改行为"是两件事；`MemoryCatalog` 里三条 `risk` 就是这件的登记。
  - 触发条件：多账户真实使用（同一台机器 ≥2 个账户各自诊断/预警）时。
  - 做法：`StoragePaths.accountPath(id, …)` 分区 + 首访迁移（照 `WatchlistStore` 的
    `migrateFromOldLocation` 写法）+ 读路径一律带 accountId；做完把 `risk` 清空
    （`MemoryCatalogTest` 会逼着改）。
  - 验收：`MemoryCatalogTest` 的三条 risk 清空后仍绿；两个账户各诊断一次，互相看不到对方的"上次经验"。

- [~] **用真实会话替换上下文压缩评测的合成语料**（2026-11-11 部分完成：工具链与双档语料已就位，
  见「上下文压缩评测：接上真实语料」；剩余部分等真实长会话攒够，触发条件未变）
  - 现状：`jujin-agent-harness/src/test/resources/eval/context-recall/` 里 15 条语料
    是**按真实形状构造的**，因为本机只有一条真实会话（35 条消息 / 1125 字符）。
  - 触发条件：真实会话积累到 **十几条**（每条 ≥ 8 轮、≥ 5000 字符正文）时。
  - 做法：把 `~/.jujin-agent/accounts/<id>/sessions/<sid>/events.jsonl` 里的 `message`
    事件导出成 fixture 的 `messages`，事实从原文里人工标 2–4 个（数字/代码/日期）。
    **评测代码不用改**，只换 JSON；`fixturesArePresent` 里的条数断言要同步。
  - 验收：Tier A 15+/15+、Tier B 真模型跑通并把通过数写进 `digestBaseline()`。
  - 注意：真实语料含持仓/成本价，**入库前脱敏**（换代码、改数字），或只放本地不提交。

**启动守卫：在测试里把应用启一次（2026-11-10）**

一天之内两次「`mvn verify` 全绿、一启动就崩」：给 `ListSessions` 加 `@Symbol` 参数时多写了
`@Inject`（`Cannot combine service injection and @Symbol`）；改完没重新打包在跑旧包。
两次都瞒过了单测 —— 因为单测是直接 `new` 的，**永远不走 DI，也不走启动钩子**。

新增 `ContainerWiringTest`：真启一次应用（`FreewayApp.create(...).start()`），然后

- 取关键 bean（`TurnRunner` / `TurnFactory` / `DigestSupport` / `TurnQueue`）—— DI 错误在这里抛；
- 发一个 HTTP 请求到 `/api/sessions` 断言 200 —— 证明**真的在服务**，不是"注册了但起不来"。

做到离线且快的四个开关：`freeway.data.warmup.skip=true`（冻结数据，跳过一切采集）、
临时探测的空闲端口、surefire 的 `JJ_HOME/JJ_DATA` 指向 `target/`、`shutdownHook(false)` + 测试里 close。
耗时约 8 秒。

**反向验证**：把那个 `@Inject @Symbol` 重新埋回去 → 守卫立刻红，报的就是
`Cannot combine service injection and @Symbol`。

顺带修了 `ApprovalExpiryTest` 的竞态：它用 `submitInteractive`（异步）却不等后台收尾，
`@TempDir` 在那一轮还在写盘时被删 → JUnit 报 `failed to close extension context`。
改用同步的 `runInteractive`（这些用例只验事件，不需要异步）—— 这个问题只在全量跑时出现，
单跑测试运气好就过了。

**结论**：改了 DI / 模块装配 / 启动钩子，`mvn verify` 通过**不算验证过**，要跑
`ContainerWiringTest`（现在它在 `verify` 里）。

### 两处坑各自的守卫

| 坑 | 守卫 | 能抓到吗 |
|---|---|---|
| `@Symbol` 混用 `@Inject` | ①启动守卫（容器直接拒起）②`noParameterMixesInjectAndSymbol` 静态扫源码，报**文件:行号** | ✅ 两条都反向验证过 |
| jar 没重新打包 | **启动守卫**：`BuildFreshness.enforce()` 在 `AgentApp.main` **第 -1 步**执行 —— jar 比源码旧就拒绝启动（`-Djj.jar.freshness=warn|off` 可降级）。只在"jar 位于源码树里"时检查，部署产物不受影响 | ✅ 真机验证：touch 一个源文件后跑 jar → 直接起不来并点名是哪个文件；加 `warn` 能起但打 WARNING |

**为什么 jar 新鲜度必须放在启动时**：verify 的顺序是 `test → package`，测试跑在打包**之前**
——在测试里比"jar 比源码旧"永远成立，正常开发会被它自己判红；跳过它又正好漏掉危险场景。
真正能判断的时刻是"准备跑这个 jar"的那一刻，也就是启动时。检查本身在
`ContainerWiringTest` 里有三条测试（陈旧拦截 / 新鲜放行 / 部署产物不检查）。

**统一入口**：`ContainerWiringTest.noStaticAssemblyProblems` 一次扫完两类问题并打一张表
（`@Inject/@Symbol 混用: N 处`、`jar 新鲜度: …`）。严重性不同所以处理不同：
DI 混用**直接失败**（容器必崩）；jar 陈旧**只告警**（verify 的 `test → package` 顺序决定了
在测试里判红会拦住每一次正常开发），真正的闸门在启动时。

静态检查第一版用 `contains("@Symbol")`，**漏掉了全限定写法**
（`@com.jujin.freeway.ioc.annotation.Symbol`）—— 而坑恰恰埋在全限定那一次。
改成正则 `@(\w+\.)*Symbol\b` 才抓到。凡是"扫源码的守卫"，都要按最坏写法验证一遍。

**TUI 渲染 Markdown（已完成，2026-11-10）**

在此之前 `model_delta` 拿到什么就打印什么：`##`、`**`、`|` 原样漏出来。Web UI 还没有，
而 TUI 是最主要的交互面，这个不能凑合。

**为什么按整行渲染，不逐 token**：流式增量会切在语法中间（`**毛利` 要等后面的 `**` 才知道
该加粗），表格列宽还要看整块。按行渲染天然避开这两件事，代价是正文"逐行出现"而不是逐字蹦 ——
可接受，`⚙ tool` / `思考中…` 已经在提供"它在动"的信号。

`MarkdownRenderer`（cli 模块，**不引第三方**）：标题 / 列表（有序保留编号）/ 引用 / 围栏代码 /
表格 / 粗体 / 行内代码 / 链接。宽度一律用 JLine 的 `WCWidth.wcwidth` 算**显示宽度**，
不是 `String.length()` —— 中文占两列，用字符数算表格必歪。`NO_COLOR` / `TERM=dumb` /
非 TTY 时输出纯文本（不留转义序列，输出进文件不能是脏的）。

真机抓出两处缺陷（都已补测试）：
1. **列表续行重复编号** —— 一条长要点折成三行，每行都顶 "1. "，读起来像三个并列条目；
   改成续行只缩进。
2. **折行没扣前缀宽度** —— 整行超出 3 列，终端自己硬折，把"资金"劈成"资"+"金"。

验证：`MarkdownRendererTest` 15 例，含"分三次喂 vs 一次喂输出相同"、"未闭合围栏不吞后文"、
"中文宽度下表格列对齐（比较**显示列号**而不是 char index）"、"整行不超终端宽度"。
真机（tmux + `TERM=xterm-256color`）：表格列对齐、代码块保留缩进且 `**` 不被当加粗、
引用显示为 `│`、列表续行缩进正确。

**PM 档案：身份 + 判断史（最小版，2026-11-10）**

背景：用户提出"把 PM 伙伴化"。对照 cindy 的伙伴设计（Profile/SOUL + canonical 时间线 +
可压缩上下文，且"压缩/重建/换模型都不改身份"）后判断：**只借聚合，不借交互主体**。

理由：PM 需要的是**可校准**，不是**可信人格**——人格连续会让模型为了不打脸而坚持错判；
而 cindy 伙伴的群聊/自主轮/IM 绑定对投顾是危险的默认值。同理也**不**做 subagent 化：
PM 自己调工具会重复取数、时延翻倍、不可复现，还会打掉 `CompletenessGate`
"PM 拿到全部声明输入"这个前提。

素材本来就在，只是散装：`InvestStyle`（javadoc 写着 "the agent's soul"）、
`DiagnosisMemory`、`decision_ledger`。缺的是"这位 PM 说过什么、后来怎样"的**视角**。

- `DecisionHistoryPort`（新端口）：决策账本的**读**侧。与 `AttributionPort` 分开 ——
  后者明确只暴露写（"分析师路径没有读账本的需要"），现在需要读的是另一个消费者
- `PmProfile`（assess）：风格档案 + 时间线 + 统计。四个风格天然是四个 PM，各一条时间线
- `GET /api/pm/{style}`：档案（label/patron/coreBelief/风险/口吻）+ 判断史 + 统计 + **口径说明**

**口径写死在 PmProfile 里**（这是"准不准"的数字，散到展示端各算各的就完了）：
未回填的不进胜率（诊断当天不可能知道未来收益，把 null 当 0 会把近期判断算成零收益）；
胜率按方向算（看跌要跌了才算对；HOLD 无可证伪方向不计入）；方向样本 <10 条不给百分比
（3 次全对就是 100%，比没有更有害）。口径说明随 JSON 一起返回。

**真机看"像不像履历"**：往临时账户库塞 12 条真实形状的决策（9 条已回填），
`GET /api/pm/value` 输出：档案「价值逆向 / 查理·芒格·李录·段永平」+ 判断史按日期倒序
（`2026-11-03 600519 BUY 仓位25% 置信0.79 T+5 +2.84%`）+ 人话总结
"12 次判断，已回填 9 次；方向样本只有 7 条（低于 10 条不给胜率——几次全对不等于能打）"。
**读起来确实像履历**：能看到"它一贯买什么、买了之后怎样、什么时候改主意"。

验证：`PmProfileTest` 7 例（口径）、`PmRoutesTest` 4 例（契约：未回填必须 null、
样本不足不给胜率、口径随数据返回、未知风格退回默认）。反向验证：把未回填当 0 算 → 1 红。
启动守卫顺便抓到一次真实错误：`PmProfile` 没绑定时容器起不来（`MissingBindingException`）。

**未做**：让 PM 成为可对话主体、自主取数、多 PM 协作；`byMonth` 分组已写但接口未用（留给 UI）。

### PM 置信度自动校准（2026-11-10）

PM 每轮报的 confidence 是**自评**：0.8 那些判断实际只对五成，这个数就一直虚高着，
而下游（仓位、界面"高置信"标签）都在当真用。现在用**回填收益**纠正它。

`ConfidenceCalibrator`：按原始置信度分桶（0.5–0.6 / … / 0.9–1.0），算每桶方向命中率，
校准值 = `w × 桶内命中率 + (1−w) × 原始值`（`w = 桶样本数/5`）。

**为什么不是整体减一个偏移**：整体平移不改变排序，按阈值筛出的子集一模一样 ——
等于什么都没校准。分桶才能纠正"越自信越离谱"这种非单调偏差。

三条安全阀：全局样本 <10 条不校准（拿 3 条数据校准比不校准更危险）；桶内样本少就向原值收缩
（1 条命中率不是 0% 就是 100%）；HOLD 不参与（没有可证伪方向）。账本里的 `confidence`
**原值不动** —— 那是"当时说了什么"的事实，校准只是读取时的视图。

**样本内 vs 样本外**（这次最重要的方法论）：把每桶映射成它自己的命中率、再用这个分去筛同一批
数据，好结果是**算出来的**。所以接口同时给两个数：

| | 意思 |
|---|---|
| `calibrationEffect` | 样本内（同批拟合又评估）—— **几乎必然好看，只作对照** |
| `calibrationOutOfSample` | 前 60% 校准、后 40% 验证 —— **这才是证据** |

真机（塞 24 条"越自信越离谱"：0.9 档 12 条只对 2 条，0.65 档 12 条对 10 条）：

```
可靠性表   0.6–0.7  12 条 → 命中 83%
           0.9–1.0  12 条 → 命中 17%
样本内     按原始分筛出 12 条（胜率 17%）→ 按校准分 12 条（胜率 83%）
样本外     前 14 条校准、后 10 条验证：原始分选出 0 条（无样本）→ 校准分 10 条（胜率 80%）
置信度     0.63 → 0.83，0.68 → 0.83，0.66 → 0.83（这一档被上调，因为历史命中率高）
```

顺带修掉一个**自己埋的误导**：样本外"选出 0 条"时原本打印"胜率 0%"——
"什么都没选"被读成"选出来的全错"。改成 `null` + "无样本"。

验证：`ConfidenceCalibratorTest` 8 例（样本不足不校准 / 过度自信下调 / 校准不足上调 /
稀疏桶收缩 / HOLD 排除 / 未回填排除 / 空选择无胜率 / 效果按子集比），`PmProfileTest` 7 例。

### 回测决策落库 + 历史收益回填（2026-11-10）

目标：让 PM 档案有足够样本做可靠性曲线。回测本来就是历史重放，收益现成。

- **`source` 列（V601 迁移）**：`diagnosis`（真实诊断，带 LLM 自评置信度）/
  `backtest`（回测重放，策略规则，**无自评置信度**）。两者不能混 —— 拿两种不同的东西
  拟合同一条校准曲线，得到的数字既不能解释也不能用。`PmProfile` 默认只看 `diagnosis`
- **`BacktestLedgerWriter`**：只写有方向的成交（Enter/加仓→BUY、Exit/减仓→SELL），
  **HOLD 不写**（没有可证伪方向）；`confidence=null`；`diagnosisId` 稳定拼法保证重跑幂等
- **回填复用 `LedgerBackfill`**（口径完整：入场取次日收盘、按策略 horizon、超额对基准、MAE）

**过程中挖出两个既有缺陷**（都不是这次新增的代码）：

1. **回测引擎的 sink 从来没接上**：`BacktestJobService` 走的是 5 参 `run(...)`，
   sink 是 `BacktestEventSink.noop()` —— 于是 `Started`/`OrderExecuted`/`Completed`
   三类事件**从未发出过**（只有 `Progress` 走另一条回调）。`BacktestEventBridge` 实现了
   `BacktestEventSink` 却没人把 bridge 传进去。修法：`Listener` 加三条回调，`run` 传真 sink，
   handler 转发给 bridge。
2. **落库不能走异步事件**：修好后事件能到了，但 `Completed` 比 `OrderExecuted` **先到**
   （总线异步派发），回填时表里还是空的。改成在引擎回调线程里**同步写**，回填放在 `done`
   （持久化之后）—— 数据走同步、展示走事件。

**真机验证**：momentum 回测 2026-06-01~09-01（40 天观察期，后面还有 45 个交易日数据）→
落库 **25 条**、回填 **25 条**，`ret_at_horizon`/`excess_at_horizon`/`mae` 都是真实值
（如 `603259 BUY 2026-07-02 +28.86%`、`688017 BUY 2026-07-02 -38.64%`）。
`GET /api/pm/momentum?source=backtest` 能按 PM 视角读出来，默认 `source=diagnosis` 里
看不到回测行（隔离成立）。

**跨年回测实测（2024-01-02 ~ 2025-09-01，momentum，5 只票）**：404 个交易日、
落库 **60 条**、回填 **57 条**。但**校准曲线跑不出来** —— 见下。

### 一个必须记住的结论：回测样本**不能**喂置信度校准

跑完才发现：`ConfidenceCalibrator` 需要每条的**自评置信度**，而回测决策的 `confidence`
是 null（策略规则没有自评，这是当初刻意的设计——把策略分数当"LLM 的自评"混进同一条曲线，
得到的数字既不能解释也不能用）。所以接口如实返回：

```
校准: 还没有可校准的判断（未回填或全是 HOLD）  applicable=false
可靠性表: []
样本外: 训练段只有 34 条，不足以校准，样本外验证不成立
```

现在能算的只有**方向胜率**（不需要置信度）：57 条方向样本命中 21 条 = **36.8%**；
BUY 38 条平均 -0.24%（12 条正收益）、SELL 19 条平均 +0.48%（9 条负收益）。
这是**策略**的成绩，不是"置信度准不准"。

**这一环已补上（2026-11-10，见下"策略分数 → 置信度"）。**

**迁移的坑**：V601 是 `ALTER TABLE ADD COLUMN`，不幂等。正常升级路径没问题（迁移器按版本登记），
但"迁移账本丢了、表还在"的坏态会撞 duplicate column —— 已在迁移文件里注明是库损坏态、
需手工补登。`AccountSchemaMigrationTest` 也改成更faithful的模拟（只回退 V601 那条，
而不是整张账本）。

**明确不学**：Goal 六态/预算/校验器（我们是单轮问答）、多方言层（只接 OpenAI 兼容）、
MountSource/LSP/workspace/ACP（与股票分析无关）。

## 2. 剩余

无必须项，也无"待做但排期"的项。

- **P2 方案评估：完成（2026-11-16，仅文档）** —— 能力手册 / 只读 research subagent /
  消息级 rewind 三选一的可实施设计见 `docs/p2-evaluation.md`；建议优先 P2c rewind，
  P2a 条件性，P2b 暂缓。P2 不打包成一个版本。
- A 批 / B 批 / C1–C6 / C10 / C12 / C13 全部收口。
- **C11 端口化：完成**（quant + assess 双向，主源码对 `storage.db` 的 import 为 0，脚本阻断）。
  上层债务**已清零**（22 → 0，2026-11-10）——见「M1」。
- **D14 可复现性：完成**（评分缓存生产启用，2026-11-18）。
- **D15 线程所有权：前半完成（作业作用域试点 + 归属声明），后半 `ExecutorRegistry` 评估后不做**
  —— 理由见 D15 段：已无不设主的池，收益只是"名字集中"，代价是 40+ 处并发语义搬动。
- 事件流保留（只在超阈值时删增量）：完成，见"事件流保留"段。
- **目标结构与迁移方案**：见 `docs/target-structure-2026-11-11.md`（从 agent 的本质推出，
  不是排期承诺）。S1（`runs`）→ M2、S1b（取消即作废）、S2（`effects` 抽出）均已完成；
  目标结构的 S1–S6 已全部落地（S6 的"时钟"部分；其正文提到的调度拆分见待办）。
  另有两组待办：S5 清出的三处账户串味（需磁盘迁移）、调度器的触发/定义分离。

### 站点配方界面：列表 / 编辑 / 试抓 / 保存（2026-11-10，✅ 已完成）

**产品定案**：站点配方属于**用户配置**，不是 agent 自动生成的东西。依据是当天那组实测 ——
三个看起来合理的模板两个是废页，机器判断题面不可靠，人一眼能看出是验证码页。
agent 提议这条线**本轮不做**（触发条件见「评估：站点配方能否由 agent 驱动」）。

**后端**（4 条新路由，121 → 125）：

| 路由 | 作用 |
|---|---|
| `GET /api/sites` | 合并视图（内置 + 用户），每条带 `source` |
| `PUT /api/sites/{id}` | 用户增改；内置条目拒绝（只读） |
| `DELETE /api/sites/{id}` | 删用户条目；内置拒绝 |
| `POST /api/sites/verify` | **试抓一次，不落盘**；同一条 `WebFetcher` + `ContentQuality` |

**「试抓」与运行期同源**：`ContentQuality.boilerplateReason` 从 abilities 抽到 content，
运行期的 `web_fetch` 与界面的「试抓」调的是同一个方法。这条纪律写在需求里也写进了代码——
两套判据必然漂移，本项目在指标计算和 Schema 上都吃过这个亏。

**保存的安全边界**（都是实测过的坑）：
- 只替换 `websearch.sites` 这一节，LLM key / 端口 / 调度参数原样保留（有测试钉住）；
- **config.json 解析失败就拒绝写**：覆盖一个读不懂的文件等于替用户删掉整份配置；
- 内置条目只读，界面点"复制"是新建一个换 id 的用户条目。

**前端**：`components/SiteRecipes.vue` 挂进 `SettingsView`——列表（带来源徽标）、
编辑弹窗（id/名称/模板/参数）、按声明参数生成示例值输入、「试抓一次」回显
状态码/正文长度/疑似反爬/摘要、保存与删除。

**前端已验证**：用 brew 装了 node 26，`npm run build`（= `vue-tsc -b && vite build`）
通过；`mvn -o clean verify`（**不跳过前端**）也整链通过，`copy-frontend` 把 dist 收进
`target/classes/frontend`。1300 个测试全绿。

组件写法刻意保守：**不用 `h()` 渲染函数**，列表是普通 `<table>` + scoped 样式，
只依赖 `NButton`/`NInput`/`NModal`/`NCard` 四个模板组件。理由：`h()` + `DataTableColumns`
的泛型在类型检查里最容易出"编译过、运行时渲染错"的问题，而这个界面的复杂度不值得冒那个险。

### 观察项（✅ 已确认，2026-11-10）：PmPrompt 的"分支条件"还留在 node 层

**状态：已核实属实，当前不改。** 2026-11-10 逐行核对过：

- `assess.node.PmDecider`：`debateRounds` / `riskRounds` / `debateCompress` 三个字段由
  `@Symbol("${DIAGNOSIS_DEBATE_ROUNDS:…}")` 等注入（构造器第 48–50 行）；
- 同一类第 97–98 行把这三个值原样传给 `assess.render.PmPrompt.build(ctx, input, memory,
  debateRounds, riskRounds, debateCompress, activeStyle)`；
- `PmPrompt` 只消费、不判断。

也就是说分层仍然成立（`node` 决定、`render` 只说），只是**决定逻辑目前是纯配置**，
没有条件分支。触发条件见下，到了那天再动。

**现状**：提示词装配在 `assess.render.PmPrompt`，但它被参数化的三个量 ——
`debateRounds` / `riskRounds` / `debateCompress` —— 是 `assess.node.PmDecider` 上的
`@Symbol` 配置字段，由 `PmDecider` 读进来再当成实参传给 `render`。
即：**"生成什么文本"在 render，"要不要多说两轮"在 node**。

**今天没问题**：这三个量目前是静态配置（`DIAGNOSIS_DEBATE_ROUNDS` 之类），没有条件分支，
`PmDecider` 传参一次到位。

**什么时候会变成问题**：一旦提示词要**按市场状态分支**（例如极端行情换一套风险措辞、
或按行情热度决定压缩与否），改动会落在 render，而**触发条件天然来自 node/graph**
（那里才有上下文与当日数据）。届时 `PmPrompt` 就得回头看 `FlowContext` 自己判条件，
或者 `PmDecider` 里长出一段"算几轮"的逻辑 —— 两边都会破坏现在的分层。

**届时的做法**（现在**不要**提前抽）：
把"要不要压缩、加几轮辩论"收敛成一个**纯函数放 `core`**，与 `DebateConvergence` 邻近
（那本来就是"辩论要不要收敛"的判定），签名只吃可判定的输入、返回一个记录类型的决策；
`node` 负责取上下文调用它，`render` 只吃结果。这样分支理由与文案仍然分居两侧，但**谁决定**只有一处。

**不改的理由**：现在只有一个实现、没有分支，抽出来就是一个参数搬运层；
第二个消费者（`DiagnosisFreshness.logicHash` 已经用到这两个轮数）目前也只读不判。

<details>
<summary>刻意<b>不</b>动的遗留（再来人别当漏网之鱼）</summary>

- `AdjFactorStore(Path)` 构造器仍在测试/工具里用 —— 但它现在打开的就是 `quote.db`，
  与生产同一个后端，**不是**第二套存储实现了。
- 磁盘评分缓存已生产启用（工厂调用 `withAppDir`）；写入原子化，清理按文件写入时间。
- `MarketDailyStore.encode`/`decode`（旧 chunk 载荷编解码）只剩测试在用，
  生产读写走 `daily_universe` + `bars`；保留作历史载荷格式参考。
</details>

---

## 3. 必须记住的约束

1. **每项做完跑 `mvn verify` 全量**，别只跑单模块。三道护栏是这批重构唯一的兜底。
   ⚠️ **统计测试数不要数 `*/target/surefire-reports/*.txt`** —— 报告跨次累积，
   改包名（`quant.FactorMathTest` → `quant.factor.FactorMathTest`）或删类之后
   旧报告赖着不走，会虚报几十个测试和偶发 error。要准数就 `mvn clean verify`，
   或者 `git clone` 一份干净树跑（2026-11-10 就因此把 1096 误报成 1209，且混进
   一个 11-06 的残留 `MarketDailyStoreDegradationTest`，报 3 个 error）。
2. **审批策略**：无人值守用 `unattended`（WRITE 拒绝、绝不 ASK——没人回答会把这一轮永远挂住）；交互式靠客户端传 `hitl:true` 才收紧，不传则全放行（保住没有审批界面的 Web）。
3. **事件顺序不对称**：`AgentLoop` 先发 `finished`，`TurnRunner` 之后才写 `turn_state`。**停止订阅要以 `turn_state` 终态（IDLE / AWAITING_USER）为准**，`finished` 只作兜底——否则会漏掉挂起信息（踩过）。
4. `TimingGate`(75/60/45，下单门控) 与 `StrategyParams.TimingPolicy`(65/50/40，仓位槽位) 是**两个不同机制**，数值不一致不是 bug。
5. `Sessions.main()` 是固定会话 id ⇒ 授权按会话累积、重启才清；多用户/远程部署前必须改成按请求身份。
6. **高危区不要碰**（会作废回测基线）：因子数值/带宽/窗口、财报披露日模型、`AiguPattern` 阈值、`StrategyParams` 各数值、评分缓存版本键、成交/费用/出场顺序、策略 id 与结果文件名。
7. **跑技术指标预计算必须用 HotSpot，不要用 OpenJ9**（2026-11-09 实测）：
   Eclipse OpenJ9 0.63（IBM Semeru 25）的 JIT 会把 `IndicatorCalc.bollinger` 的
   `BigDecimal` 累加算成 0 —— 第 ~5k 次调用后每只股票都抛 `ArithmeticException: divide by zero`，
   而 `computeStock` 没有兜住，**整只股票的技术因子全部丢失，日志只有一行 WARN**。
   A/B（同版本号 25.0.5.0.3、真实数据副本、3 个交易日）：HotSpot 15,632 行 / 0 失败；
   OpenJ9 4,418 行 / 3,739 只失败。`-Xint` 与 HotSpot 均正常，`ma()` / `kdj()` 不受影响。
   复现程序：`/tmp/jj-repro/Repro3.java`（需 `-cp jujin-agent-market/target/classes`，
   且**必须调用真实编译出的类** —— 把源码抄进独立类反而不复现，是 JIT 编译上下文相关的）。
8. **技术指标不再只在周任务里算**：`precomputeIncremental` 已补上 Step 3（tech）。
   此前日常增量与 `POST /api/precompute/factor` 都不算 tech，导致 `tech_indicators`
   在"重建因子库"之后长期为空，4 个技术因子按 NEUTRAL(50) 静默参与评分。
   **2026-11-09 已在真实数据上补齐历史**：5,797,996 行 / 1172 个交易日 / 0 只失败（164 秒），
   日期集合与 `precomputed_factors` 完全一致，每日覆盖 4387–5212 只（均值 4947）；
   只有 2 只新股（K 线 < 20 根）当日没有技术指标，属正常。
   ⇒ **技术因子从"中性 50"变成真实值，历史评分与回测结果都会变**，旧回测基线不可直接对比。

---

## 4. 小尾巴

- `BacktestAbility:138` 注释仍提已删除的 `BACKTEST_SLOTS`
- `~/.jujin-agent/config.json` 存有 API key 且曾在对话中出现 → **建议轮换**
- Web 前端审批卡片未做（`/api/sessions/{id}/approvals` 契约与测试已就绪）
- `/bt`（回测）尚未在 TUI 实测

### 策略分数 → 回测决策的置信度（2026-11-10）

走的是**不动 `Order`** 的那条路：

- `SignalProvider.lastScores()`（默认空实现）：`ScoringSignalProvider` 在 `evaluate` 时
  记下当日 `标的 → compositeFor(策略)` 的映射
- 引擎把这批分数**跟着待成交订单走到成交日**（订单隔日开盘成交），只带本次成交的标的
  （全市场几千条的映射进事件没有意义，还会顺 SSE 推给浏览器）
- `BacktestEventSink.onOrderExecuted` 加 5 参重载（默认委托旧签名），`Listener` 同步加
- `BacktestLedgerWriter`：`confidence = 分数/100` 归一化；**分数缺失写 null**（不补 0.5，
  否则校准曲线会凭空多出一档）

**第一次跑出可靠性曲线**（跨年回测 2024-01-02~2025-09-01，momentum，404 交易日）：

```
落库 73 条 → 回填 70 条，其中 57 条带置信度（0.49–0.785，均值 0.676）

【可靠性表】置信区间 → 实际命中
  0.0–0.5    1 条  命中 0   0.0%
  0.5–0.6    3 条  命中 1  33.3%
  0.6–0.7   39 条  命中 15 38.5%
  0.7–0.8   14 条  命中 4  28.6%      ← 更自信反而更差
整体方向胜率 34.3%（70 条）；BUY 46 条 / SELL 24 条
```

**结论（这才是要回答的问题）**：曲线跑出来了，它说的不是"校准有效"，而是
**这个策略分数与后续 40 天方向几乎没有正相关**（甚至反向）。校准据此把 0.7–0.8 档从 0.785 压到
约 0.36，于是"按校准分 ≥0.7 筛选"选出 **0 条** —— 这是**诚实的输出**，不是 bug：
给定这段历史，没有哪一档配得上"高置信"。样本外同样（原始分筛 12 条胜率 25%，校准后 0 条）。

**两个必须说明的限制**：
1. 宇宙只有 5 只票（临时数据目录，warmup 只采了自选），样本 57 条、桶内 39/14/3/1；
2. horizon 40 天，且这段区间动量策略本身是 -15% —— 胜率低既有分数问题也有行情问题。
   **换全市场 + 更长区间**才能下"分数有没有预测力"的最终结论。

**另外一个诚实性细节**：BUY 46 条里 38 条有分数、SELL 24 条里 19 条有分数 —— 有些
卖出判断的标的不在当日候选池里（分数不过门控），所以没有分数。这类样本进不了校准桶，
但**照样进方向胜率统计**（它是有方向的判断）。

### 全市场跨年回测：分数没有预测力，校准拿到的是无效输入（2026-11-10）

把 5 只票换成全市场真数据（`JJ_DATA=~/Projects/jujin-agent-market/data`：`bars` 1118 万根 /
1172 个交易日 / 每日 4.4k–5.2k 只），momentum 跑 2022-01-04 ~ 2025-09-08，893 个交易日。

**先修掉一个正好卡住这件事的缺陷**：`AttributionStore.recentDecisions` 把读取上限写死 500 ——
那是按"展示一页"定的，却被校准、筛选效果、样本外验证一起用。一次全市场跨年回测落几千条，
曲线会静默地只反映最后几百条，还随新数据整体滑动，而标签仍写着"全量校准"。
改成端口常量 `MAX_ROWS = 20_000`（统计口径）+ `DEFAULT_ROWS = 50`（默认），
`PmProfile.STATS_ROWS` 显式要全量；展示仍由调用方 `limit` 收敛（handler 侧封顶 500）。
两条守卫都反向验证过（退回 500 → 单测变红：`expected: <600> but was: <500>`、
`expected: <20000> but was: <500>`）。

回测本体：**-21.15%**（基准 399006 **-11.72%**）、Sharpe -0.37、最大回撤 33.8%、94 笔成交；
决策落库 **239 条**、回填 **200 条**，其中 **129 条带分数**。893 天里有 100 天的 5 个因子在
`factor.db` 缺失、走了内存实时补算（结果文件记 `realtimeSupplementedStocks=489275`，
同参重跑未必逐位一致）。

**校准曲线（账本口径，产品接口同源）**

```
置信区间    样本   命中率
0.6–0.7      5     60%
0.7–0.8     18     78%
0.8–0.9     91     45%
0.9–1.0     15     40%     ← 最自信的一档最差
样本内  原始分筛 124 条 49% → 校准分筛 18 条 78%（闭环自证，等于算出来的）
样本外  原始 36 条 53% → 校准 16 条 50%；换一种切法 43%→47%；阈值抬到 0.75 反而更差
```

→ **没有可复现的增益**，方向还随切法翻转。

**榜内口径（985 个 Top10 样本 / 100 个选股日，前瞻 40 日，不依赖成交）**

| 对照 | 结果 |
|---|---|
| 扣当日可投资域中位 | -2.85pp，跑赢中位 34.6% |
| 对 399006 | 指数 +1.12% vs 榜内 -3.76%，差 **-4.87pp**（t=-6.13） |
| 非重叠子样本（20 个时点） | -6.44pp（t=-4.61） |

按年：2022 **-4.0pp** / 2023 **-3.7pp** / 2024 **-5.5pp** / 2025 **+3.9pp**（样本 185）。
分数三分位：低 -2.19 / 中 -4.81 / 高 -1.52 —— **非单调**，高分组不更好。
逐日"当日最高分 vs 最低分"：100 天里高分赢 45 天。

**结论**：`综合分/100` 当置信度这个映射**没有证据支持**，2022–2024 还是反向的，2025 又翻正
—— 它随市场环境变号。校准器本身没坏（分桶、向桶内命中率收缩、样本不足不校准、样本外、
nullable 语义都按设计工作），坏的是**输入**；而跨期符号翻转会让统一拟合互相抵消，
产出"50% 上下的假平衡"——样本外 53%→50% 就是这个机制。

**决定（2026-11-10，用户）：`confidence` 先留着不写 null。** 理由是"现在不行不代表学习迭代后不行"
—— 分数会随因子/权重演进，留着重跑就有对照基线；把列清空反而让"后来变好了"这件事无法回看。
代价照旧写在上面：下游不能把 `source=backtest` 的置信度当概率用，校准曲线也只能当"这段历史的实况"。
要真正判定分数的截面排序能力，得把每日**全截面分数**落盘（现在只落 Top10 日志），
做同日分组检验 —— 那是数据管道改动，不是策略改动。

**顺带发现**：`POST /api/backtest/run` 解析了 `topN` 却从没传进 `Request` —— 死参数。
**已修，见本文件末尾「目录布局定稿 + 两个"传了不生效"的参数」**。另：`StoragePaths.resolveApp()` 当时是"env → 固定安装路径"，并非"从 jar 位置推导"，
裸启动的 app 根恒为 `~/Applications/jujin-agent`。**已按"拷到哪就在哪运行"改掉，见本文件末尾**。

### 目录布局定稿 + 两个"传了不生效"的参数（2026-11-10）

**三个根，按"丢了会不会疼"切分**

| 根 | 位置 | 环境变量 | 可丢？ |
|---|---|---|---|
| 私有根 | `~/.jujin-agent` | `JJ_HOME` | 否（配置/账户库/会话/产物） |
| 程序根 | **jar 所在目录**（`<app>/versions/<ver>/x.jar` 时取其两级上） | 无（不可配） | 是（换一份即可） |
| 公开数据根 | 默认 `$APP/data` | `JJ_DATA` | 是（重采） |

**私有根名固定 `~/.jujin-agent`**：不随版本改名——改名会让"备份哪棵树"变成一道追忆题，
而照旧文档 `mv` 过的机器会拿到空私有根、账户库却留在旧名字下。所以撤掉改名方案，
只剩一道防呆：`~/.jujin8` 存在而规范名不存在 → 拒绝启动并打印 `mv` 命令（程序不替人搬家）。

**私有根不下沉一层**（讨论过 `~/.jujin-agent/data`）：备份=`拷一棵树`已经是最简形态；
`config.json` 在最顶层一眼能找到；下沉只换来"配置与数据分居"，而两者本来就都不可丢。
迁移成本则是把账户库路径、文档、测试全改一遍 —— 换不来实际收益。

**公开数据根的规则（默认自包含，显式指定优先）**

1. `JJ_DATA` 显式设置 → 用它（与 `config.json` vs 环境变量同一条原则：人明确说了就听人的）
2. 没设 → `$APP/data` **已初始化**就用它（装好即用的自包含形态）
3. 也没有 → 在 `$APP/data` 上初始化

**"已初始化"必须有标准**：含 `.jujin-data-root` marker 或至少一个公开库文件。
只有目录、没有内容的**空壳不算数**——否则它会让"数据根存在吗"永久为真，把 JJ_DATA 挡在门外
（这是真实踩过的坑，反过来也正是 `ensureRoots()` 当初把 env 摆在最前面的原因；现在从根上修掉）。

三条新诊断（都非致命，但要说出来）：`DATA_ROOT_EMPTY_SHELL`（空壳按未初始化处理）、
`DATA_ROOT_IGNORED`（两处都有数据时，程序根里那份没被用）、`DATA_ROOT_MISSING`（JJ_DATA 指向不存在的路径）。

**程序根没有写死的位置，也没有配置项**（2026-11-10 撤掉默认路径与 `JJ_APP`）：
**拷到哪运行，哪里就是程序根**。`<dir>/jujin-agent.jar` → 程序根 `<dir>`；
`<app>/versions/<ver>/jujin-agent.jar` → 程序根 `<app>`（公开数据必须跨版本存活）；
不是从 jar 跑（IDE/测试）→ 回退到当前工作目录。**没有 `JJ_APP`**：程序根不该由人配置
（配错=数据落错地方），要固定公开数据位置就用 `JJ_DATA`；测试里正是这么做的。

之所以撤掉：那个路径没人装过，却每次启动都被建出来变成一个空壳，
还让"数据根是否已存在"永远为真 —— 自包含的前提是"搬到哪都一样能跑"，没有理由替用户规定一个家。

**`ensureRoots()` 不再无条件建三个根**：私有根总建；数据根按**选定路径**建；
程序根只在数据根落在它下面时才建（自包含形态下它本来就是 jar 所在目录，早就存在）。此前 mac 上那个默认程序根每启动一次就被重建一次，
哪怕数据全在 `JJ_DATA` 指的外面、这个目录从没被读过。

**`topN` 从死参数变成真参数**：`POST /api/backtest/run?topN=N` 以前解析完就丢掉，
传与不传跑出来一模一样。现在它落成 `TradeParams.withHoldingCap(N)` —— **最多持有 N 只**，
只改 `holdCount`（原来的 `TradeParams.topN`「选股池宽度」全仓零消费方，已删除）。并由
`ScoringSignalProvider` 把**同一份** `TradeParams` 同时交给策略实例、组合构建与仓位上限
（此前策略构造时烘一份、组合层另取一份 defaults，覆盖只对一半生效）。
HTTP 参数名沿用历史的 `topN`，内部一律叫 `maxHoldings`：同一个词指三样东西（请求参数 /
选股池 / 批量评分返回前 N 名）时，读代码必乱。非法或 ≤0 直接 400（解析失败也 400，不再被
`intParam` 静默当成"没传"）；缺省 = 用策略默认。
注意它只是上限：真正持有几只还受择时 `targetCount` 约束（趋势差时自己降到 3/1/0），
所以传大于默认值的 N 不会让策略多拿票 —— 现在生效值会写进回测日志。

**顺带澄清**：agent 里"给我今天 value 选股评分 top10"走的是**批量评分**
（`GET /api/batch/scores?topN=10` → `BatchScoringService.queryScores`），那条路一直是通的；
死掉的是**回测**接口上那个同名参数 —— 同名不同路，这才是让人以为"topN 明明能用"的原因。

验证：`StrategyParamsHoldCapTest` 4 例（反射逐字段比对：只有 topN/holdCount 变，
其余 38 个字段必须原样；cap≤0 原样返回；每个注册策略都能用覆盖参数构造）、
`BacktestJobServiceTest` 新增 2 例（topN≤0 → 400；topN 真的带进 Request）、
`DataRootProbeTest` 新增 4 例（空壳不算数据根 / 空壳就地初始化 / 两处都有数据要告警 /
无 marker 但有库文件算已初始化）、`StoragePathsEnsureRootsTest` 2 例。
两条关键守卫都反向验证过（目录存在即可 → 空壳测试变红；去掉 holdCount 赋值 → 上限测试变红）。

### 本轮改动的审计与打磨（2026-11-10）

改完不要急着收工：对整轮改动做了一次独立审计（布局/存储、topN/账本两条线各跑一遍只读审查），
结果是**命名问题一半、真缺陷一半**。

**修掉的真缺陷**

| 位置 | 问题 | 后果 |
|---|---|---|
| `LayoutMigration` 第 4 段 | 把诊断数据搬去 `<私有根>/cache`、`<私有根>/diagnosis`，而读侧是 `store/diagnosis/*` | 搬完等于从应用视野里消失，数据还在但没人看 |
| `StoragePaths.data()` | 只认 `<程序根>/data`，`JJ_DATA` 只有启动引导的探查器读 | 测试/工具/子命令静默写回源码树 |
| `DataRootProbe.initialize` | 见 marker 存在就返回，坏 marker 永不修复 | `readLayoutVersion` 永远是 0，"版本过高拒绝启动"失效 |
| `AnalysisBacktestRunHandlers` | `intParam` 解析失败回退默认值 | `?topN=abc`/`?topN=-5` 静默当成"没传"，服务层 400 不可达 |
| `BacktestJobService.submit` | 组合层另取一份 `defaultsFor(...).trade()` | 参数覆盖只对一半生效，将来给 cap 加仓位字段会静默失效 |
| `TradeParams.withHoldingCap` 的 javadoc | 声称"选股池同步收窄才说得通" | `TradeParams.topN` 全仓零消费方，那句是错的（同一处还补了"动量去弱留强门槛读 holdCount/2"这个副作用） |

**命名统一**（一次改到位，避免同一个词指两样东西）

- `StoragePaths.root()` → **`home()`**；`app()/data()` 保持不变。三个根＝`home / app / data`
  （代码里留 `app` 这个词：`program` 在英文里更像"进程"，不像一棵目录树的根）
- `@Inject("appDir")` → **`"homeDir"`**（56 个文件）：`appDir` 指私有根、`app()` 指程序根，
  同一个 `app` 指两个根才是真正的歧义 —— 改掉 `appDir` 之后 `app()` 就不再有歧义，
  于是 `app` 一词保留（一度改成 `program`，又按这个理由改回来）
- `Problem.Kind.APP_DATA_*` → `DATA_ROOT_*`；`DATA_ROOT_IN_BUILD_DIR` → `APP_ROOT_IN_BUILD_DIR`
  （它检查的从来是程序根，不是数据根）
- `Request.topN` → `Request.maxHoldings`（HTTP 参数名保留 `topN`）：
  `topN` 在仓库里指三样东西（请求参数 / 选股池 / 批量评分返回前 N 名），内部一律用新名字
- 测试类 `StoragePathsAppRootTest` → `StoragePathsProgramRootTest`；`StrategyParamsHoldCapTest`
  → `StrategyParamsHoldingCapTest`（并把反射守卫从"只测 momentum"扩到四个预设 ——
  只测一个预设时，"Builder 默认值恰好等于该预设值"的字段漏拷也能通过）

**其它清理**：`TradeParams.topN`（零消费方的存档字段）、`DataSource.APP_DATA_INIT`（"待初始化"是状态不是来源，状态已由 `DATA_ROOT_EMPTY_SHELL` 表达）、`freshCopy()`（无生产调用）、`LayoutMigration` 恒为 0 的 `skipped` 字段与假日志、无用的 `fallbackAccount` 参数、
字典序粘在一起的日志标签；`StoragePaths` 的死方法 `resolve(Path,String)`/`layout()`、死常量
`STORE_ACCOUNTS`、指向旧路径 `store/accounts` 的注释；`Request.of`、handler 里 5 个未用 import；
`PmHandlers` 每请求多读一遍全量历史（`Dossier` 直接带出 `stats`）；`PmHandlers.limit` 的
`?limit=abc` 从 500 改成回退默认（原来抛 `NumberFormatException` → 500）；触顶 2 万行时记一条告警。

**文档**：`STORAGE.md` 整篇按三根/五库重写（原来停在 `v0.0.20` 的 kline 文件树时代）；
`AGENTS.md` 模块表从"五个"更正为八个；体量口径统一为一次实测值（私有根 14M / 公开根 18G /
factor.db 17.5G）。

### 结构审计：口径、单一实现与职责边界（2026-11-10 第二轮）

第二轮审计只看**结构合理性与一致性**（三份独立只读审查：布局/存储、回测参数链路、PM 统计）。
修掉的问题里，有一半根本不是命名问题，而是**同一条链路上有两个真相**。

**会算错数的（已修）**

| 问题 | 后果 |
|---|---|
| 置信度口径混用：诊断写 0–100、回测写过 0–1，而校准/阈值全按 0–1 | 校准桶**永远为空**却报 `applicable=true`，verdict 还说"N 条样本已用于校准"——看着像"这段历史没有偏差" |
| 方向判定三份实现，都不认 `OVERWEIGHT`/`UNDERWEIGHT` | 真实决策五值里的两个（加重/减轻仓）被当成"无方向"，**排除在所有胜率与校准之外**；而它们认的 `加仓/买入` 库里根本不会出现 |
| `market/stock_info.jsonl` 写私有根、两处从公开根读 | 可重建缓存被写到一个地方、从另一个地方读，读方基本读不到 |
| 迁移把旧库 `market.db`/`fundamentals.db` 搬进公开根 | 五库布局下没有消费者，`DataRootProbe.isInitialized` 也不认 → 迁完等于把垃圾挪个地方（测试还把旧名字钉成了期望） |
| 根解析两份实现（`StoragePaths` 静态初值 vs `DataRootProbe`） | 探针展开 `~`、认 `-D`、拦 `.jujin8`，静态块只读裸 env —— `-DJJ_HOME=/x` 时日志路径与注入路径分属两个根 |
| `recentDecisions` 把逐行映射包在 `try` 里 | 一行 `backfilled_at` 解析失败就让整页**静默变短**，与这个类自己"统计不能被静默截断"的原则直接冲突 |
| 触顶判定 `out.size() >= cap` | 库里正好 2 万条时会误报"被截断"；改成 `LIMIT cap+1` 探针 |
| `recordDecision(..., source)` 的 SQL 没有 `source` 列 | 参数被静默丢弃，全靠列默认值"碰巧正确" |
| `ScheduledTasks` 膨胀检查查 `store/fundamentals.db`、`store/market.db` | 这两个文件在新布局里不存在 → 检查永远不触发；改为查 `PUBLIC_DBS` |
| `StorageWiring` 建旧根符号链接失败就静默换 `homeDir` | 同一次启动里两个私有根并存（`StoragePaths.home()` 的二十多处直接调用仍指向新根） |

**结构收敛（已做）**

- **PM 档案只读一次**：`dossier` 原来读两遍（一次 limit、一次全量），而 `summary` 用的是**展示窗口**那份 —— 同一个响应两个窗口、一个标签。现在读一次全量，`timeline` 取前 `limit` 条
- `effect`/`outOfSample` 从 `PmProfile` 迁进 `ConfidenceCalibrator`：它们与 `hit`/`direction` 同源，分开放必然长出第二份"方向命中"判断（第一轮已经长出过一次）
- 删掉 `historyFor`、`byMonth`、3 参 `dossier`（均无生产调用方；`historyFor` 还是"再读一遍两万行"的入口）
- `source` 加白名单校验：写错一个词以前会得到"这个 PM 没有历史"的空档案 200，现在是 400 并回显合法值
- 展示上限常量（500）从 `data/port` 搬回 web 层：端口不该知道"一页"是什么
- **回测参数只有一个装配点**：`ScoringSignalProvider` 构造即接收 `TradeParams`（策略实例与组合构建用同一份），删掉 `withTradeParams` 与靠 `equals` 短路维持的双路径；工厂只留一个 `create`
- `Request` 的 8 参兼容构造器 → 具名工厂 `Request.basic(...)`（`null,null,null,Map.of()` 那种靠数位置的调用没人看得懂）
- "价值策略"的身份改由 `TimingPolicy.mode() == CONTRARIAN` 判断，不再按策略 id 认字符串
- 命名：`minHolding/maxHolding` → **`minHoldingDays/maxHoldingDays`**（和 `holdCount` 只差三个字母，一个论天一个论只，是全链路最容易读错的一对）

**刻意没做（附理由，避免下次重新论证）**

- `StoragePaths` 按职责切三刀（StorageRoots / PublicLibraries / AccountPaths）：要动 `AgentApp` 启动序列，且与"根解析统一"耦合，单独做只会多出第四个根概念 —— 等下次动启动流程时一起做
- `LayoutMigration` 拆成 mover / 迁移清单 / 骨架三块、两套 marker 与版本号统一（`.jujin-data-root` 的 `layout=1` vs `.layout-v2` 的 `3-roots`）：本轮只修了会**算错**的部分（旧库搬迁、骨架目录）
- 4 个艾古家族插件收敛到抽象基类（约省 40 行重复）、`createStrategy(trade, timing)` 收成 `createStrategy(StrategyParams)`、`Request` 拆 `Timing`/`Overrides` 两簇：都是纯结构收益，留作下一轮

### 全仓清理与模块划分评估（2026-11-10 第三轮）

第三轮把范围放到整个仓库（8 模块 / 726 个 java 文件），做三件事：清冗余、收敛结构、
评估模块划分。以下按"结论 → 依据 → 刻意不做"组织。

#### 一、清掉的冗余

| 类别 | 内容 | 证据 |
|---|---|---|
| 死方法簇 | `TencentFqKLineClient.fetchFactors` + 嵌套 `FactorPoint`、`ValuationScoreUtil.ttmEpsFromCacheLines`/`priceRank52w`、`MarketDailyStore.getAllChunks`/`ChunkEntity`、`AdjFactorStore.derivePoints` | 全仓 0 调用；活路径分别是 `AdjFactorBuilder`、`ttmEpsFromEpsRows`、`getAllChunkMatrices`、`buildFromDividends` |
| 不可达分支 | `FuyaoClient.fetchIndustry` 恒 `return null`（上游 2026-07 起 404），两个调用方 `if (ind != null)` 恒假 | 删方法 + record + `formatIndustry` + 两处死分支 |
| 死字段 | `SectorCache.parseCache` + `FileCache` | 读写 0 次；紧邻的注释已写"不再有文件解析缓存"——注释与代码直接矛盾 |
| 死常量 | `StoragePaths` 9 个（`MARKET_NEWS/FUNDFLOW/MARGIN/VALUATION/ANNOUNCEMENTS/CONSENSUS`、`OUTPUTS_BACKTEST_LATEST/LOG`、`OUTPUTS_RECOMMENDATIONS`） | JSONL→SQLite 迁移后的遗物，0 引用 |
| 死类 | `ConfigBootstrap`（46 行 + 测试 80 行） | 主源码 0 调用（三处引用全是注释）；配置解析的单点本来就是 `EnvCascade` |
| 重复实现 | `clamp(v)→[0,100]` 6 份（5 份逐字相同）→ 统一 `FactorMath.clamp`；"区间交易日计数" 8 份 → `TradingCalendar.tradingDaysBetween`；`ScheduleManager` 自带整套 cron 解析（与 `CronDelay` 哨兵值都不同）→ 委托 | 同包同算法各写一份，改一处必漏另一处 |

#### 二、修掉的行为缺陷（不只是整洁）

| 位置 | 问题 | 后果 |
|---|---|---|
| `MaintenanceHandlers` 的 ledger-import | 写死 `diagnosis/memory` 字面量 | `LayoutMigration` 把它搬去 `store/diagnosis/memory` 后，端点**恒扫 0 个文件**却返回 200 |
| `TurnFactory.recorder()` | 自己 new 一个**不带 hub** 的 recorder | 经它写入的 steer/排队消息只落盘、推不给 SSE —— 前端要等重连才看得到 |
| `harness` → `assess` | `model instanceof assess.runtime.LlmAgentModel` 才能开流式增量 | 外壳层认识领域实现；换模型实现（测试替身/第二供应商）增量静默失效。已把 `withDelta` 提升为 `AgentModel` 端口默认方法，依赖降为 test |
| `abilities` 命名空间 | `com.jujin.agent.support.portfolio.PortfolioService` 逃逸在模块命名空间外 | 该 package-info 写的"support > 5 个就拆模块"判据实际已到 12 个，因为分居两包**没有任何统计能同时数到** → 已并入 `abilities.portfolio` |

#### 三、新增护栏（比拆模块便宜，且是拆之前的必要条件）

现有三道脚本守的都是"已知退场"和"已发生的越界"，没有一条守**边界朝向**：

- `check-packages.sh`：`storage.port/model/spi` 不得依赖 `db/adapter/web`（契约面只许依赖契约面）
- `check-packages.sh`：**端口化债务** —— 起初是棘轮：`abilities` 8 个、`app` 12 个文件直连 `storage.db`
  （分层前 9 / 13），这条纪律以前只对 quant/assess 生效（上两层比中间层还松）。
  一次改完要动 20 个文件，所以用 `scripts/port-debt.txt` 做基线：**新增即红，存量只减不增**。
  **2026-11-10 已清零**，基线文件现在是空的、语义改成零容忍 —— 清的路径见下文
  「端口化债务清零」一节（P0–P3 四批，22 → 0 的全过程）
- `check-retired.sh`：`harness` 主源码不得出现 `com.jujin.agent.assess.`（连全限定名一起抓，
  import 审查对它无效）；`com.jujin.agent.support.*` 为退役命名空间

#### 四、模块划分评估

判据（前三条决定"该不该拆"，后三条决定"拆了有没有意义"）：
①规模 >20k 行或 >150 文件；②一个模块里"改它的理由" ≥4 且互不相关；③根包占比 >40% 先做包内重排；
④层次不可合并性；⑤新模块若只有 1 个消费者则不拆；⑥边界必须能被脚本断言。

| 模块 | 规模 | 判定 | 理由 |
|---|---|---|---|
| data | 27.7k/206 | **拆 1 个**（`storage`：`data/db` + 路径/探针/格式，约 9.5k/41） | 五类变更原因混在一个 artifact；唯一独占 sqlite/h2 依赖；包名不变 → 0 处源码改动，只改 pom。**本轮未做**（要动 5 个 pom + 测试目录） |
| assess | 12.2k/85 | 保留 + 根包重排 | 46 文件/7.4k 行（61%）平铺根包，接口/存储/渲染同层 |
| abilities | 4.9k/25 | 保留（命名空间已统一） | 2.4k/12 文件、只有 1 个消费者，拆模块无收益 |
| app | 9.0k/63 | 保留 | 它不是"装配"，是**传输层 + 组合根**（51% handler、13% scheduler）。拆 web 模块 = 把 app 复制一份 |
| runtime / harness | 2.9k / 2.2k | **不合并** | `data` 依赖 runtime 但绝不能看见 TurnRunner/SessionHub，合并会把最底层与最外壳焊死；此轮补了 runtime 的 package-info 把边界写死、修了 pom 描述 |
| quant / cli | 14.7k / 1.9k | 不动 | 根包已清空、包级 DAG 有脚本守；cli 零内部依赖 |

**明确不建议的动法**：`data/adapter` 独立（2026-08 才合并回来，1664 行/21 文件/零外部消费者）、
`port` 独立（Maven 无法强制"只准用端口"）、`app` 拆 web 模块、为改名而改 artifactId。

**留给下一轮**（附理由，避免重新论证）：`storage` 拆分、`AttributionStore`（823 行/4 张表）
按职责拆四个 store、`ScoringSignalProvider` 与 `BatchScoreEngine` 两份 `buildScore`/`mean`/`cheapness`
（逐字节相同）合并 + `StockScore.fromJson` 收掉两个解析器、`StoragePaths` 七关注点分家、
`assess` 根包 46 文件分包、`data/web`（网页抓取/文档/报表）迁出 data 模块。

### 模块划分落地（2026-11-10）：拆出 storage

按第三轮评估执行第一项。**拆分前先破了环**，否则新模块只会把结重新打一遍。

#### 一、先解环：把采集编排搬出 `storage.db`

`storage.db` 原来向外依赖 10+ 个网络/采集类（`DataCollector` → `TencentFqKLineClient`/`DataFeed`、
`DataBackfillService` → 各 Collector/Client…），而 `data` 根包的服务又要用 `storage.db` 的 store ——
**双向依赖**，按文件数切一刀会得到一个互指的两模块。

- 5 个"采集编排/缓存"类搬出 `storage.db` → `com.jujin.agent.market.collect`：
  `DataCollector`、`DataBackfillService`、`ValuationCache`、`MarginCache`、`SectorCollector`
- `DataReadinessChecker`（读库做覆盖度体检）搬去 `com.jujin.agent.market.health`
- `EastMoneyDividendClient.DividendRecord` 提到 `storage.model`（存储层要用，但不能依赖客户端）
- `AccountContext`、`cron` 包随之下沉到存储层

之后 `storage.db` 只剩对**可下沉类型**的依赖（`StoragePaths`/`Market`/`KLineBar`/`TradingCalendar`/…），
环消失了。

#### 二、新模块 `jujin-agent-storage`

装：`storage.db`（29 文件）、`storage.port`、`storage.model`、`data.cron`，以及根包的存储基础设施
（`StoragePaths`/`StorageLayout`/`DataRootProbe`/`RootResolution`/`EnvCascade`/`StoreFormat`/
`AtomicFile`/`DataUtils`/`DataReadException`/`AccountContext`）与基础值类型
（`Market`/`Exchange`/`Board`/`KLineBar`/`DatedLine`/`StockIdentity`/`StockInfo`/`TradingCalendar`）。

**包名一个没改** —— 所以是 0 处源码改包，只有 pom 与测试目录在动。

代价与取舍（写在 pom 注释里）：`com.jujin.agent.data` 这个**根包**被两个模块共用（拆包）。
Java 类路径下没问题（最终 shade 成一个 jar），但代价是"按包名判断模块归属"的脚本会失效 ——
所以 `storage → data` 这条边界交给 **Maven 自己**（若依赖上去就是模块环，构建直接失败），
其余方向仍由 `check-retired.sh` 的 `layers()` 断言。

#### 三、护栏同步

- `check-packages.sh` ⑤（契约面反向依赖）的路径改到 `jujin-agent-storage/...`
- `check-retired.sh` 新增：`storage` 不得依赖 runtime/quant/assess/abilities/harness/app

#### 四、assess 根包重排（已完成）

根包原来平铺 46 文件 / 7.4k 行（模块的 61%），接口、存储、渲染、LLM 传输全在一层。现分为：

| 子包 | 内容 |
|---|---|
| `assess.store` | `DiagnosisStore`、`DiagnosisMemory`、`MemoryFileIO`、`NodeDetailCache`、`AnalystCache` |
| `assess.llm` | `LlmClient`（端口）、`LlmClientDefault`（实现） |
| `assess.render` | `ReportGenerator`、`DiagnosisPrompts` |
| `assess.contract` | `PipelineContract`（并入已有的 16 个输入/输出 record） |

**三条纪律**（上一轮两次回退的原因，这次逐条绕开）：

1. **测试与类一起 `git mv`**：`DiagnosisStoreTest`、`ReportGeneratorTest`、`LlmStreamParserTest`
   跟着落到新包，同包访问保留，不必为了测试而放宽封装；
2. **用 javac 的 `找不到符号 / 符号: 类 X / 位置: 类 a.b.C` 三元组驱动补 import**，每轮重编译，
   200 → 62 → 44 → 0；不要用 grep 猜"谁引用了谁"（会同时改多和改漏）；
3. **旧 FQN 与嵌套类型单独一步处理**：`import ...assess.DiagnosisMemory;` 这类行要整串替换，
   `LlmClientDefault.FastLlmClient` 这类嵌套形式要保证外层类可解析。

**可见性**：`DiagnosisPrompts` 的 4 个 prompt 构建方法、`DiagnosisMemory` 的
`importanceFrom`/`expiresAtFor`/`countable` 改为 `public` —— 它们分别被根包 8 个类与统计测试使用，
跨包后必须放开；这是有意为之，不是泄漏（javadoc 已注明用途）。

**顺带修掉的依赖方向**：`LlmStreamParser`（纯增量拼接，只依赖 `AgentTurn`/`ToolCallAccumulator`）
从 assess 下沉到 **runtime**。harness 主源码要用它解析流式增量，此前表现为 harness → assess 的
编译依赖（把它降成 test scope 后主源码就编译不过）—— 现在依赖方向回到 `runtime ← harness`。

#### 五、app 分层文档

`jujin-agent-app` 加了 `package-info.java`：把 `web`（传输）/ `app`（装配）/ `analysis`（跨域接线）/
`scheduler`（能力端口的定时实现）四件事分别回答什么问题、各自不该放什么写清楚，并说明
"web 不拆模块""scheduler 不上移"的理由 —— 组合根本来就该看见所有模块。

### 包级依赖体检（2026-11-10 收尾）

三项模块划分落地后，对**全部 64 个包 / 256 条跨包依赖**做了一次环检测（含通配 import）。

**先说结论：没有模块级环**（Maven 本身也不允许）。包级环分两类：

- **父子环**（`data` ↔ `storage.db`、`assess` ↔ `assess.store` 等 19 对）：根包与子包互引。
  这是"根包里还留着 DAG 引擎与分析器基类"的正常形态，不构成设计问题 ——
  `quant` 当年把根包清空后才消除同类现象，`assess`/`data` 的根包仍是工作区。
- **同层环**（真正要清的）：初次扫出 3 个，本轮清掉 2 个：

| 环 | 成因 | 处理 |
|---|---|---|
| `harness.agent` ↔ `harness.loop` | `harness.agent` 只有 `AgentTurn` 一个类，而它被 `TurnFactory` 用、又用 `TurnRunner`（单向拆不干净） | 合并：`AgentTurn` + 其两个测试并入 `harness.loop`，`harness.agent` 包消失 |
| `data.adapter` ↔ `data.collect` | `MarginAdapter` 要写 `MarginCache`（collect），而 `DataBackfillService`（collect）要用 `DbKLineAdapter`（adapter） | `MarginAdapter` 并入 `data.collect`（它本就是"采集并落缓存"的一类） |
| `assess.assess` ↔ `assess.contract` | `contract.PmInput` 里装着提示词装配（调用 `assumption`/`catalyst` 提取器） | **已修**：装配搬到 `assess.render.PmPrompt`，`PmInput` 退回纯数据视图 |

**结论：同层包环 0 个。** 父子环（根包 ↔ 子包）保留，那是"根包里还有引擎/基类"的正常形态，
`quant` 清空根包后才消失同类现象，`assess`/`data` 的根包仍是工作区。

**PmPrompt 这一刀的要点**：`PmInput` 原本是"core:pm 能读哪些 KEY"的数据契约，却顺手做了提示词装配
（拼行情、财务、记忆、辩论摘要、假设/催化），于是一半逻辑属于 contract、一半属于 render。
搬出去之后 `render → contract`、`render → assess.assess`、`assess.assess → contract` 全部单向；
装配规则一行没改（分段计量、记忆去重、顺序都原样），只是换了家。

> 体检脚本口径：扫描 `src/main` 的 `package` 与 `import com.jujin.agent.*`（含 `.*` 通配），
> 以"同层（非父子）互引"判定环。父子环不计入 —— 那会把每个有子包的项目都判红。

### data 根包分层（2026-11-10）

`data` 根包原来平铺 65 个类，与 8 个子包互相引用（父子环）。现在把每个根类都归了层，
根包清空，`data` 内部互引对归零：

| 子包 | 装什么 |
|---|---|
| `data.client` | 数据源客户端与 HTTP 底座（腾讯/东财/新浪/巨潮/财联社/同花顺…、`HttpExecutor`、限流、ticker 归一） |
| `data.derive` | 从原始数据算出来的东西（复权因子链、成交额补齐、板块派生/加速度、Infoway 富化） |
| `data.service` | 门面服务（`QuoteService`、`SectorRSService`、`FundamentalsRefreshService`、`DataFeed`） |
| `data.gateway` | 行情网关（`MarketDataGateway` 端口 + 实现） |
| `data.index` | 股票索引与富化（`StockInfoIndex`、`StockInfoEnricher`）—— 从 gateway 分出来，消掉 `adapter ↔ gateway` 的环 |
| `data.account` | `AccountStore`、`WatchlistStore`、`AlertService` |
| `data.event` | `MetricEvent`、`NotifyEvent`、`DiagnosticContext` |
| `data.wiring` | 各 Wiring 与 `DataModule` |
| `data.collect` | 采集编排（此前已建）：`ConsensusCollector`/`MarginCollector`/`ValuationCollector` 等并入 |

依赖方向因此变成单向：`client → (storage)`、`index → client`、`adapter → index/client/gateway(端口)`、
`derive → client/index`、`service → 全部下层`、`wiring → 全部`。

**方法**：`git mv` + 包声明 + 全仓 FQ 替换 + **javac 报错驱动的 import 补全**（同前）。
测试随类迁移（17 个），跨包后必需的包私有成员（如 `FundamentalsClient.parseLicp`、
`EastMoneyKLineAmountClient.secid`）改为 `public` —— 它们是测试用的可观测面。

### app.web 底座下沉（2026-11-10）

`app.web ↔ app.web.handler` 的父子环来自"基础设施放在父包、使用者放在子包"：
handler 要 `ApiSupport`（响应/参数解析）、`ApiException`（错误映射）、`SseBroadcaster`（推送），
而父包的 `HttpModule` 又要 import 全部 handler 来注册路由。

处理：这三个类下沉到 **`web.support`**（`web/support/` 此前只有 `AnalysisSerialization`），
`web` 只留 `HttpModule`（唯一路由注册点）、`LlmGate`/`LlmGateFilter`、`AnalysisLimits`。
依赖随之变成 `handler → support`、`HttpModule → handler + support`，单向。
顺带删掉空掉的 `web/event` 包。

> 判据：**"谁被 28 个 handler 都需要"** 的东西属于底座包；"注册所有人"的那个类只能在上层。

### assess 根包分层（2026-11-10）

assess 根包原有 35 个类平铺，与 7 个子包互相引用（父子环）。现在根包清空，分四层：

| 层 | 包 | 内容 |
|---|---|---|
| L0 | `assess.core` | 词汇与纯类型：`KEY`、`DiagnosisResult/Event/Freshness`、`DagNode`/`NodeOutput`、`InvestStyle`、`PromptRules`、`TokenCounter`、`MarketLabels`、`MemoryCaliber`、`SearchRouter`、`DebateConvergence`、`AnalystRegistry`、`AnalystRole`、`NodeLabels`、`DiagnosisPort`、`AiguFactorSnapshot`、`AiguQuantFactorSource`、`ClientDisconnectedException` |
| L1 | `assess.node` | 管线节点与写作器：`PlanMaker`/`TradePlanner`/`PmDecider`/`ReflectionEngine`/`DataAssembler`/`ResultAssembler`/`LlmNodeRunner`/`DiagnosisInterceptor`/`QualityGuard`/`CompletenessGate`/`NodeTasks`（后三个 2026-11-11 从 graph 迁入：它们是**节点**，产出 `NodeOutput`，不是图机） |
| L1 | `assess.engine` | 诊断引擎门面：`DiagnosisEngine`/`DiagnosisPort`(见上)/`DiagnosisReplayService` |
| L1 | `assess.flow` | **图机**：`TaskGraphDriver`（`@name` 解析）/`GraphSource`（图是数据）/`NodeAttributionInterceptor` —— **不认识任何节点** |
| L2 | `assess.assembly` | **装配与编排**：`PipelineAssembly`（名字 ↔ 实现）/`AnalyseGraph`（跑一次诊断）—— 唯一允许认识全部节点的地方 |

依赖只能向下：`assembly → flow/node/engine → core`，`contract/render/llm/store/debate` 各自只依赖 core。
（`assess.graph` 这个包 2026-11-11 已撤销：`flow` 只认名字，`assembly` 才认识实现。）

**过程中推翻了自己的一个结论**：上一轮我用"类名在同一文件里出现"做环检测，得出
"35 个根类里有 18 个是强连通块、必须抽接口才能拆"。把**注释与字符串字面量剔除**后重算，
真实依赖图是**无环**的 —— 那些"互引"大半是 `{@link X}` 与错误文案里的类名。这个教训写进
体检口径：**判环只认 import（或剔除注释后的代码引用），不认文本匹配**。

真正需要动手的是三处，都不是接口抽取：

1. `KEY` 里有一行 `import ...render.DiagnosisPrompts`，只为注释里提到它 —— 删掉即可；
2. `AnalystRole`（新的 `core` 类）：`AnalystRegistry`（角色清单）与 `InvestStyle`（各风格
   角色权重表）都要引用 7 个角色名，而这些名字原本定义在 {@code assess.assess} 的实现类里。
   把常量提到 core，实现类的 `ROLE`/`LABEL` 变成别名 —— 调用点零改动；
3. `NodeLabels`（新的 `core` 类）：`resolveLabel`/`resolveProgress` 两个纯函数既被图执行侧
   （`DiagnosisInterceptor` 打点）用、又被存储侧（`NodeDetailCache` 落盘）用，放哪一侧都会
   让另一侧反向依赖。抽到 core 后两边都只是向下依赖。

**结论：全仓包级互引对 0。** 父子环也随之消失（data / assess / app 三个根包都已清空）。

### 这条结论现在是断言，不是一次性体检

手工体检会随时间松掉，所以新增 `scripts/check-cycles.sh` 并绑进 `verify`：

- **只认 `import`**，不认文本匹配（上一节的教训）；注释、字符串里的类名不当依赖；
- **父子关系不计**（`x` 与 `x.y` 互引是层内拆分不到位，不是环）——判定口径与上表一致；
- 输出的是**互相 import 的那一对**（A ↔ B），不是 SCC 全量，便于直接定位；
- 反向验证过：临时造两个类互引，脚本以 exit 1 失败并打印
  `assess.core <-> quant.factor`，删掉后恢复绿。

顺带：`check-packages.sh` 的端口化债务棘轮从 22 行收到 20 行
（`DataRefreshService`、`ScheduledTasks` 在分层后不再直连 `storage.db`）。

### 改名：`analyst` → `assess`（模块 + 根包，2026-11-10）

**问题不是"名字不好听"，是语义撞车**：模块根包叫 `analyst`，里面装着 13 个角色类也得叫
`analyst` —— 于是 `Analyst`（一个角色）只能住在 `analyst.analyst`，而 `AnalystRegistry`
（角色清单）住在根包。同一个词既要指"这个系统"，又要指"系统里的一个角色"。

**改法**：系统叫 `assess`（评估诊断），角色仍叫 `analyst`。

| 改前 | 改后 |
|---|---|
| `jujin-agent-analyst` / `com.jujin.agent.analyst.*` | `jujin-agent-assess` / `com.jujin.agent.assess.*` |
| `com.jujin.agent.analyst.analyst.AnalystNews` | `com.jujin.agent.assess.analyst.AnalystNews` |

**为什么是 `assess` 而不是 `diagnosis`**：这个模块不只有诊断，还有校准与评估
（`ConfidenceCalibrator`、`PmProfile`、`DiagnosisFreshness`——那是"回头看准不准"，不是"今天怎么判"）。
`diagnosis` 会同时低估它、并与 `DiagnosisEngine`/`DiagnosisResult` 撞声。

**为什么连模块名一起改**：九个模块一直是「模块名 = 根包名」1:1
（`jujin-agent-market` ↔ `com.jujin.agent.data`），`check-deps.sh` 就是按这个规律
用 `com.jujin.agent.<模块名>.` 前缀判引用的。只改包不改模块，等于给自己造一个例外。

**范围**：144 个 java 文件 / 540 处引用（模块外 35 个：app 24、abilities 8、harness 3——最后一个是
test 作用域）、5 个 pom、4 个守卫脚本、`bin/backend.sh`、5 个文档。

**没有迁移风险**：全仓没有把类名/包名持久化（唯一一处 `getClass().getName()` 是异常文案），
所以老库、老会话事件、老诊断历史都不受影响。

### 决定：`Diagnosis*` 不改名（2026-11-10）

改完 `assess` 之后有个自然的追问：要不要把 15 个 `Diagnosis*` 类也改成 `Assess*`
（`DiagnosisEngine` → `AssessEngine` 等）。**结论：不改**，两条理由：

1. **会变成 `assess.engine.AssessEngine`** —— 包已经叫 assess，类再叫 Assess，
   就是把刚在包层面拆掉的同名问题原样装回去，只是升了一层。
2. **`diagnosis` 主要长在对外契约上，不在实现里**：
   工具名 `deep_diagnosis` / `get_diagnosis_timing`（模型可见）、SSE 事件 `diagnosis_node`、
   磁盘目录 `store/diagnosis/{history,index,memory,analyst-cache,node-cache}`（用户已有数据）、
   账本列值 `source='diagnosis'`、配置键 `diagnosis.*` → `DIAGNOSIS_*` 环境变量（用户 `config.json` 里写着）、
   前端 `stores/diagnosis.ts`、资源 `graphs/stock-diagnosis.json`。
   彻底消除这些是**产品换词**，要配磁盘迁移、配置兼容、账本旧值处理、工具名与前端同步；
   漏任何一处都不是编译错误，而是静默失效（配置被忽略、老历史读不到、按 source 过滤少一半）。

**由此定下三个词的分工**（写进 `assess/package-info.java`，防止后来人再纠结）：
`assess` = 子系统（模块/包）、`analyst` = 角色（7 个，住 `assess.analyst`）、
`diagnosis` = 一次诊断动作（类型/事件/存储/工具名）。

**顺带修的真缺陷**：`DiagnosisStoreV2` 的 `V2` 是死版本号 —— V1 早已删除，
类注释里还写着 "Replaces the single-file DiagnosisStore (V1)"。这违反 `STORAGE.md`
自己定的「单数、小写、无版本号」，已改回 `DiagnosisStore`（12 个文件 / 54 处，纯内部改动；
存储格式版本本来就由 `StoreFormat` 独立记录）。历史文档（CHANGELOG、带日期的审计报告）保持原样，
那是当时的记录，改了等于篡改。

### P0 落地：storage 命名空间独立（2026-11-10）

完整评估见 `docs/architecture-evaluation-2026-11-10.md`。P0 是它列的第一步，因为它不改语义、
不碰装配、不动数据，却能把一块 237 文件的审计盲区补上。

**做了什么**

| 动作 | 规模 |
|---|---|
| 包名 `com.jujin.agent.market.*` → `com.jujin.agent.storage.*`（`db`/`port`/`model`/`cron`/根） | storage 内 112 个文件 |
| 模块名 `jujin-agent-market-storage` → `jujin-agent-storage`（恢复"模块名 = 根包名"） | 4 个 pom + `backend.sh` + 守卫 + 文档 |
| 模块外按**类名**精确改写（不能整串替换：`com.jujin.agent.market.session.*` 属 data 模块，不能动） | 304 个文件 / 1044 处 |
| 17 处 `import com.jujin.agent.market.*;` → `storage.*` | 通配 import 只能人工判断归属 |

**改名当下立刻暴露的东西**（这正是这次拆分原本丢掉的价值）：

1. `check-deps.sh` 把 storage 加回 `MODULES` 后**立刻红了 5 个模块** ——
   `quant`/`assess`/`abilities`/`harness`/`app` 都在用 storage 的类，却都靠 `data` 的传递依赖。
   已给这 5 个 pom 补显式声明（compile）。**反向验证**：摘掉 `quant` 的 storage 声明 → 立刻报红，
   加回去 → 绿。这条断言此前对 storage 完全失明。
2. `data` 模块的两个测试（`StableStockInfoTest`、`TencentFqKLineFactorTest`）找不到 `Market`/`KLineBar`
   —— 它们**没有 import，靠"同包"解析**，因为拆包前两者都在 `com.jujin.agent.data`。
   这是"跨模块同包"耦合真实存在的最直接证据：编译器替它兜着，人看不见。

**守卫同步**：`check-packages.sh` 的三处 `import ...data.db.` 模式改 `storage.db.`（端口化棘轮基线
`scripts/port-debt.txt` 的路径不变，因为它记的是 abilities/app 的文件）；`check-retired.sh` 的
`layers jujin-agent-storage ...` 与"不能靠包名判断 storage→data"那段说明一并改写。

**验证**：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不增不减，五道守卫全绿。

### P1 落地：runtime 分五层 + AgentTurn 消歧（2026-11-10）

评估文档 §5 说的"32 类平铺、四簇混装"，与 `assess` 根包当初同一种病。现在按**变更理由**分五层：

| 包 | 类数 | 装什么 |
|---|---|---|
| `runtime.core` | 10 | 值类型与最小契约：`AgentTurn`（模型的一次响应）、`AgentMessage`、`AgentModel`、`ToolSpec`、`StopReason`、`AgentEvent`、`CostTier`、`Sensitivity`、`AgentBudget`、`SteerNote` |
| `runtime.tool` | 8 | 工具协议：`Tool`、`ToolRegistry`、`ToolPolicy`、`Ability`、`AbilityContext`、`ApprovalPolicy`、两个工具异常 |
| `runtime.context` | 5 | 上下文压缩：`ContextPolicy`、`ContextCompressor`、`ContextDigest`、`DigestSupport`、`KeyFacts` |
| `runtime.event` | 7 | 事件协议与流解析：`RunSink`、`EventProtocol`、`EventGroup`、`SessionEventType`、`SessionEventNormalizer`、`LlmStreamParser`、`ToolCallAccumulator` |
| `runtime.loop` | 1 | `AgentLoop` —— 唯一同时认识上面四层的地方 |

依赖方向 `loop → {tool, context, event} → core`，同层不互引（`check-cycles.sh` 断言）。
两个决定值得记：

- `ToolSpec` 放 core 不放 tool：`AgentModel`（core）要引用它——模型收到的工具描述是**值类型**，
  放 tool 会形成 `core ↔ tool` 环；
- `ToolCallAccumulator` 放 event 不放 tool：只有 `LlmStreamParser` 用它（增量拼帧的中间状态），
  放 tool 会让 `event → tool`，而现在两者都只依赖 core。

**消歧**：`harness.loop.AgentTurn` → **`TurnExecution`**。原来 `runtime.AgentTurn`（41 行，模型的一次响应）
与 `harness.loop.AgentTurn`（300 行，一轮执行）同名，IDE 里只能靠 import 猜。三个测试随之改名
（`TurnExecutionTest` / `TurnExecutionCancelTest` / `TurnExecutionFailureTest`）。

**过程中踩到并修正的一处**：批量改名时 `\bAgentTurn\b` 把 `com.jujin.agent.runtime.core.AgentTurn`
的尾段也换成了 `TurnExecution`，导致 harness 测试报"程序包 runtime.core 里没有 TurnExecution"。
教训：**同名类重命名不能用纯词边界替换**，FQN 里的类名段也是"词"。已还原并全量验证。

**验证**：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不增不减，五道守卫全绿。

### P2 落地：切出 session（2026-11-10）

评估文档 §3 的第一刀：`data` 里三块与行情无关的东西中，**会话事件流**是唯一被 `harness`
大量使用的那块（23 个文件），也是让"一轮对话骨架"依赖整个采集层的直接原因。

**切出来的模块**：`jujin-agent-session` ↔ `com.jujin.agent.session`
（`SessionStore` / `SessionRecorder` / `Sessions` + 6 个测试），依赖 `runtime + storage`。
自己带 `SessionModule` 管绑定 —— 一个模块不能自己装配，就还不是模块。

**可测的收益**（依赖矩阵实测）：

| 模块 | 切之前 | 切之后 |
|---|---|---|
| `harness` 编译路径 | `runtime, data, storage` | `runtime, storage, session`（`data` 降到 **test** scope） |
| `data` | `storage, runtime` | `storage`（会话迁走后再无 runtime 用途） |
| `session` | — | `runtime, storage` |

`harness` 主源码对 `data` 的 13 处引用，全是为了写会话事件；现在它连 `data` 都不用见了。

**两个护栏自己抓出来的问题**（都不是我发现的）：

1. `check-unused-deps` 报 `session` 声明了 junit 却没用 —— 因为测试还在 `data` 里。
   顺着这条提示把 6 个会话测试搬过来，`data` 从此不持有它们。
2. `check-deps` 报 `data` 声明了 `runtime` 但主/测试都不再引用 —— 会话是它唯一的 runtime 用途。
   摘掉后 `data` 变成只依赖 `storage` 的干净叶子。

**装配**：`SessionModule` 加进 `FreewayApp.create(...)`；两个手工装配的测试
（`ModuleAssemblyShapeTest`、`DiagnosisPipelineAssemblyTest`）同步补上 —— 少了它，
`SessionHub` 会因 `MissingBindingException` 起不来，`ContainerWiringTest` 之外没人会告诉你。

**验证**：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不增不减，五道守卫全绿。

### P4 落地：切出 indicators（2026-11-10）

`data.indicator` 的 4 个类（`IndicatorCalc` / `IndicatorService` / `TechnicalSummary` / `RiskMetrics`，
937 行）是**纯计算、零 IO**，只为了 `KLineBar` 一个值类型就挂在采集模块里；
而 `quant`（tech 因子预计算）与 `assess`（技术面摘要进提示词）为了这几个纯函数，
把整个采集层拖进了编译路径。

现在是独立叶子：`jujin-agent-indicators` ↔ `com.jujin.agent.indicators`，只依赖 `storage`。

**命名用 `indicators` 而不是评估里的 `numeric`**：判据与下面 P3 的 `documents` 同一条 ——
名字要精确等于内容。里面装的就是技术指标（MA/EMA/MACD/RSI/KDJ/BOLL + 技术面摘要 + 风险度量），
没有别的数学；叫 `numeric` 是给出一个它并没有的承诺（将来真要放通用数值运算，再开新模块）。

**诚实说明收益边界**：`quant` 与 `assess` 仍然依赖 `data`（它们要用行情服务与缓存），
所以这一步**没有**去掉那条边。它买到的是两件别的事：
① 指标数值的改动不再混在 18.6k 行的采集模块里；
② 指标成为 `data` / `quant` / `assess` 三者共享的**叶子**，不再由最上层的消费者之一提供。

**验证**：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不增不减，五道守卫全绿。

### P3 落地：切出 content（2026-11-10）

`data.web` 的 9 个类（1,355 行）与行情无关：一半是**抓取**（`WebFetcher` 含 SSRF 防护），
一半是**文档与报告存档**（`DocumentStore`/`InboxStore`/`ReportStore`/`DocSearchStore`）。
现在独立成 `jujin-agent-content` ↔ `com.jujin.agent.content`，只依赖 `storage`。

**命名用 `content` 而不是 `documents`**：`documents` 只承认了后一半，`WebFetcher`/`SsrfGuard`
是抓取不是文档。`content` 一句话说得清职责——**把外部内容取进来、存起来、能搜**。

包按"取"与"理"分两层（不是三层，避免过度切分）：

| 包 | 内容 |
|---|---|
| `content.fetch` | `WebFetcher`（HTTP + 超时/大小限制）、`SsrfGuard` |
| `content.docs` | 文档处理与存档：`DocumentExtractor`/`PdfTextExtractor`/`MarkdownHtml`/`Charsets` + 四个 store |

**中途踩到并修正的一处方向错误**：`DocumentExtractor` 用 `WebFetcher.detectCharset` 解码字节，
于是文档抽取依赖网络抓取。把字符集判定抽成 `content.docs.Charsets`（字节→文本属于文本处理），
`WebFetcher` 反过来调它 —— 方向变成 `fetch → docs`，符合"网络依赖文本处理，而不是反过来"。

**顺手清掉的跨模块漏子**：`InboxAndExtractorTest` 原来 `new AccountStore(homeDir)` 建账户
（`data.account`）。content 不该为此依赖 data，测试改用纯路径断言。

**依赖矩阵的实测变化**：

| 模块 | 变化 |
|---|---|
| `data` | 少了 `web` 包；`jsoup` 依赖随 `MarkdownHtml` 迁走（`check-unused-deps` 抓到的） |
| `abilities` | `→ content`（原来是 `→ data` 拿这几个实现） |
| `harness` | `→ content(test)`（两个能力层级测试用），`data` 仍是 test |
| `content` | 只依赖 `storage` |

**端口这一步：按测量推迟，不按原计划硬做。** 评估里说"给 abilities 定义文档端口"，
但实测要抽的话得搬/复制 6 个 record（`WebFetcher.Result`、`DocSearchStore.Hit/Result`、
`InboxStore.Item`、`DocumentStore.SourceRef`、`ReportStore` 的返回值），而**实现只有一个**。
这正是我们自己写下的判据——"不要在只有一处消费者时提前抽端口"。
**触发条件写在这里**：出现第二个实现（外部搜索 provider、远程抓取服务、或需要在
能力测试里替换成替身且构造真 store 代价过大）时，再抽两个端口：
`WebFetchPort`（取一个 URL）与 `DocumentLibraryPort`（读/写/搜/列），**端口定义放在 abilities**
（消费者定义接口），`content` 提供实现，`app` 注入。放在 `runtime` 是错的——那里是循环原语，
不认识领域。

**验证**：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不增不减，五道守卫全绿。

### P5 收尾：`data` → `market`（2026-11-10）

切走 session（P2）、indicators（P4）、content（P3）之后，`data` 里剩下的**确实只有行情**了：
数据源 SPI 与 20 个适配器、36 个直连客户端、采集与衍生计算、缓存与服务。
名字仍然叫「数据域」，是最后一件名不副实的事。

现在：`jujin-agent-market` ↔ `com.jujin.agent.market`（131 个文件 / 81 个模块外文件）。

**改名顺手暴露了两条早已静默失效的断言**——这是本轮最值得记的收获：

| 断言 | 怎么失效的 | 后果 |
|---|---|---|
| `check-retired.sh` 的"公开库表只许由 schema 建" | 路径还写着 `jujin-agent-data/.../db/schema`，而 schema 在拆 storage 时已搬家 → glob 匹配 0 个文件 → 循环跑 0 次 | 这条断言**静默通过**了好几天 |
| `check-packages.sh` ⑤「契约面不得反向依赖实现面」 | 正则还写着 `com.jujin.agent.data.(db\|adapter\|web)`，storage/market 改名后一处都匹配不到 | 同上，且它连扫描范围都错了（`spi` 在 market 而不是 storage） |

两条都已修正，并且**都加了"先证明自己扫到了东西"的自检**：读不到表清单、契约面目录不存在或为空，
一律报错。**一条永不执行的断言比没有断言更危险**——它给出的是"已验证"的错觉。
两条都做过反向验证：重新造违规 → 立刻红 → 恢复 → 绿。

`market.spi` 现在也被纳入契约面检查（`DataSpec`/`SourceAdapter` 不得 import
`market.adapter/client/collect/store` 等实现包），这是原检查漏掉的另一半。

**遗留观察（不在本轮范围）**：`market.account`（`AccountStore`/`AlertService`/`WatchlistStore`）
是**账户私有状态**，不是行情。它更适合挨着 `session`（两者都是"私有根下的账户数据"）。
改动面 96 处引用，等有第二个理由动 `session` 时一起做。

**验证**：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不增不减，五道守卫全绿。

### account 独立：私有域的"谁在用谁"定案（2026-11-10）

`market.account`（`AccountStore`/`WatchlistStore`/`AlertService`）是**账户私有状态**，
不是行情。切出去时撞上一个真问题：两个模块**互相需要** ——

- account → market：`AlertService.check()` 要取最新价；
- market → account：`DataCollector`/`SectorDerivedService` 要读自选（采哪些票）。

Maven 直接拒建（reactor cyclic reference）。这不是靠"再拆一个包"能绕过的，必须定方向。

**定案：account 在下，market 在上**（采集读自选是真实的先后关系），
告警对行情的需求收成一个单方法口子 `account.QuoteLookup.latestPrice(code)`，
实现由 `app` 的调度器用 `TencentQuoteClient` 注入（取价失败按"本次跳过"处理，
告警是反复执行的，单次网络抖动不该让整轮失败）。

**代价与收益**：多了一个接口和一处 lambda；换来的是 DAG 成立，且 account 不再认识
`TencentQuoteClient`（行情客户端长什么样是 market 的内部细节）。

### 外部搜索：provider 抽象 + 站点配方（2026-11-10）

`web_search` 此前是一个**永远返回"未配置"的桩**。现在是真的：

| 层 | 类 | 职责 |
|---|---|---|
| 统一模型 | `SearchQuery` / `SearchHit` / `SearchResult` | 上层只认这三样 |
| provider | `SearchProvider` + `TavilySearchProvider` / `BraveSearchProvider` / `NullSearchProvider` | 各服务商方言 → 统一命中 |
| 解析 | `Hits.fromTavily` / `Hits.fromBrave` | **不碰网络**，单测可钉死 |
| 选择 | `WebSearch` | 按 `WEBSEARCH_PROVIDER` / `WEBSEARCH_API_KEY` 选，默认 `none` |
| 站点配方 | `SiteSpec` + `Sites` | 站点 + 参数 → URL（`web_fetch` 的第二种姿势） |

参照 cindy 的 web search 插件与 solon 的 websearch：**一个请求/响应模型 + 多个 provider**，
换服务商是配置的事，不是改代码的事。

**三条纪律**（都是这个项目栽过的）：

1. **未配置 ≠ 没有结果**：`NullSearchProvider` 返回 `failed=true` + 替代路径
   （`search_news` / `web_fetch`）。静默空会让模型得出"网上没这消息"。
2. **解析失败也要说清**：provider 的 catch 分支一律返回 `failed` 与原因，
   绝不返回空列表冒充"没搜到"。
3. **没有 url 的条目直接丢**：留着会让模型去编链接。

**"在搜索的基础上再实现抓取"**：`web_fetch` 现在支持 `site` + `params` 两种姿势 ——
`{"site":"eastmoney","params":{"q":"央行降准"}}` 由 `SiteSpec` 拼出 URL 再抓。
参数名按站点声明（`wd`/`q`/`keyword` 各不相同），**写错直接报错而不是 404** ——
404 会被模型读成"这个站没有这条信息"。拼接后仍走 `SsrfGuard`，站点可配不等于可以打内网。

新增测试 12 个：解析（含缺 url、limit 上限、时间解析失败）、provider 选择与降级、
站点参数编码与未声明参数拒绝。

### 站点配方实跑（2026-11-10，真实网络）

三个内置配方用同一查询词「央行降准」各跑一次（`WebFetcher` 真发请求）：

| 站点 | 结果 | 正文 | 判定 |
|---|---|---|---|
| `bing` | 200 / 714ms | 1,476 字，含真实结果（pbc.gov.cn 等） | ✅ 可用 |
| `baidu` | 200 / 2,211ms | 21 字：「百度安全验证」 | ❌ 反爬页 |
| `eastmoney` | 200 / 150ms | 491 字，全是导航壳（结果靠 JS 渲染） | ❌ 无正文 |

**两个"成功"，三种失败**：这组数据把"站点配方会烂"从担心变成了事实，
而且是最坏的那种 —— **状态码 200、看起来正常、内容毫无用处**。

由此做了三处改动：

1. **内置样例按实测收敛**：只留 `bing`。留一个跑不通的样例比不提供更坏，
   它会让"配了却没用"变成默认体验。
2. **抓取质量闸**（`WebAbility.boilerplateReason`）：正文命中反爬标记
   （安全验证 / 人机验证 / captcha / 需要启用 JavaScript）或短于 200 字时，
   在工具输出**前面**明确写"⚠️ 正文可疑：…"。**不拦截**——拦了模型拿不到任何东西；
   但要让它知道这段东西不能当资料用。
3. **内置样例的准入标准写死**：抓一次能拿到正文。这条标准同样适用于 agent 驱动（见下）。

### 评估：站点配方能否由 agent 驱动（2026-11-10）

**结论：可以做，但必须"自验证 + 用户确认"，不能让 agent 直接写。** 依据就是上面那组实测。

| 维度 | 判断 |
|---|---|
| 收益 | 有限。通用场景 `web_search(site="域名")` 已经覆盖；配方只在"参数名不可猜 + 反复查"时才有额外价值 |
| 主要风险 | **agent 会编模板**。实测里三个"看起来合理"的模板两个是废的 —— agent 凭记忆写出的只会更差 |
| 次要风险 | 配方会过期。站点改版后失效而无人知晓，比没配更坏 |
| 副作用 | 写用户 `config.json` 是持久化改动，需要确认 |

**建议的形态（三步）**：

1. **提议**：新增工具 `remember_site(siteId, title, urlTemplate, params)`，只产出候选，不落盘。
2. **自验证（不可省）**：用同一个 `WebFetcher` + `boilerplateReason` 真跑一次，全部满足才允许保存：
   - 状态 200 且未被判为可疑正文；
   - 正文长度 ≥ 500 字（搜索页有结果时通常远超此值）；
   - 正文包含查询词（或词的子串）—— 能过滤掉"能打开但没搜到"的页面。
3. **确认与过期**：写入**独立文件** `sites.auto.json`（不污染用户手写的 `config.json`，
   优先级 `config.json > sites.auto.json > 内置`）；条目带 `savedAt` / `lastVerifiedAt` /
   `verifyFails`，连续 3 次验证失败自动标"待复核"并在工具输出里提示。

**明确不做的**：让 agent 自由写地址簿（会变成一堆半坏配方）；用 LLM 判断"这个页面看起来对不对"
（人看一眼就知道是验证码页，模型反而容易自我说服）。

**归属定案**：站点配方是**用户配置**，入口在 Web UI（见「待办：站点配方是用户配置」）。
agent 只产出候选，采纳与否由人决定 —— 这与上面的实测结论一致，也避免了
"配置文件里躺着一堆没人知道来路的模板"。

### 站点配方：把契约钉死 + 配置驱动（2026-11-10）

**"模板 + 参数"是我们自己引入的形状** —— 查过 cindy 的 web search 插件（只有
`query`/`provider`/`limit`，没有站点模板）与 solon 的 websearch（同样 query 驱动），
两边都没有"漏填占位"这个问题，因为它们不让模型拼 URL。既然这个复杂度是自找的，
契约就得自己钉：

| 校验 | 时机 | 拦什么 |
|---|---|---|
| 声明 ↔ 占位一致 | 构造 `SiteSpec` 时 | 模板有 `{page}` 却没声明 `page` —— 调用方永远不会传它 |
| 占位必须填满 | `resolve()` 时 | 模型漏传参数 → URL 里留下字面量 `{page}`，站点可能返回 **200 但内容错误**的页面 |

第二条尤其重要：少了参数时 404 反而是好事（模型会换 URL），200 的空页会被读成
"这个站没有这条信息"。**新校验上线当场抓到了我自己的内置样例错误**
（eastmoney 声明了 `page` 却没有对应占位）。

**没有配方 ≠ 没路走**：站点表只是"省一步"的糖。工具面因此明确成三条路，前两条与 cindy 完全一致：

| 意图 | 用法 | 有没有配方 |
|---|---|---|
| 已知页面地址 | `web_fetch(url)` | 不需要 |
| 只知道站点 + 关键词 | 先 `web_search(site="eastmoney.com")` 拿链接，再 `web_fetch(url)` | 不需要（`site` 是**域名**，拼成 `site:` 运算符） |
| 常用站点的高频查询 | `web_fetch(siteId="eastmoney", params={q:...})` | 需要 |

为此把两个工具的 `site` 语义拆开并改名：**`web_search.site` = 域名**（cindy 的 query 驱动），
**`web_fetch.siteId` = 配方 id**。同名不同义是最容易被模型用错的地方——它会拿域名去查配方表。

**站点表改为配置驱动**（`SiteRegistry`）：读 `~/.jujin-agent/config.json` 的
`websearch.sites`，同 id 覆盖内置、新 id 追加；单条写坏只忽略那一条并 WARN，
不拖垮整张表（否则改配置就成了全有或全无）。内置的三个站点降级为**起步样例**——
站点模板是最容易过期的东西，硬编码等于把"下次改版要发版"写进设计。

### P3 端口化：最后一条也清零（2026-11-10）

`DailyBriefing`（收盘简报，347 行）是唯一剩下的债务。**它不需要新端口** —— 需要的是
把三处依赖各归各位，其中两处本来就有端口：

| 依赖 | 原来 | 现在 |
|---|---|---|
| `PublicDatabases` + 手写 `SELECT MAX(d)` | 为了拿"最新交易日" | `DataCoveragePort.QUOTE.latest()` —— **上一个端口刚建好，它成了第二个消费者** |
| `QuoteBars` | 量比的离线回退 | `KlineReadPort`（量能与复权无关，取数语义一致） |
| `PayloadStore("announcements", …)` | 自己拼表名、自己解析 JSON、直接把 `payload` 原文打进简报 | `AnnouncementPort.recent(code, since, asOf)`，返回结构化的 `Item(date, title, type)` |
| `prevClose(...)` | **定义了从未调用** | 删 |

**顺带修掉一个显示 bug**：回退分支原来把 `PayloadStore` 的 `payload()` 原样拼进简报 ——
那是一整行 `{"date":"…","title":"…"}`，用户会看到 JSON。现在端口给结构化条目，按"代码 日期 标题"排。

**`AnnouncementPort` 又一次证明"端口只建了一半"**：它当时只有 `latestDate`（体检用），
取数的人只能绕过端口直接吃 `PayloadStore`。这与 `SectorPort`（只有 latestDate，没有 query）
是同一个模式 —— 建端口时只想了一个消费者。

**棘轮基线清零**：`scripts/port-debt.txt` 现在是空文件，脚本语义也随之从"棘轮"
改成**零容忍**（文案会区分这两种状态）。反向验证：随便造一个 import `FinDataStore` 的文件 → 立刻红。

### P2 端口化：手写 SQL 收进用例级端口（2026-11-10）

**债务 3 → 1。** 剩下最后一条是 `DailyBriefing`（语义待定，见 P3）。

这一批的性质与前面不同：`DataCoverage`（abilities）与 `PreCondition`（app）**不是绕过端口，
是绕过整个存储层** —— 四条 SELECT 直接写在两个模块里，表名列名散落两层。
schema 一改名，**编译器不报**，只有运行期那条 `no such table` 的 WARN。
这正是今天修了一整天的那类失败（`check-retired` 的 schema 路径、`check-packages` 的契约面正则）。

**新端口 `DataCoveragePort`** —— 注意它按**用例**命名，不是表名：

| 元素 | 为什么这么设计 |
|---|---|
| `Dataset` 枚举（`QUOTE`/`FUNDAMENTAL`/`FACTOR`/`EVENT`/`SNAPSHOT`） | 产品口径。当前与库一一对应，但某天行情拆冷热时，消费者不该跟着改 |
| `Coverage(rows, codes, latest)` | 两个消费者要的是同一组事实："够不够用、新不新" |
| **不抛异常** | 库还没建好时返回空覆盖：对调用方来说"没建"与"没采"是同一种状态，都意味着"该刷了"；抛异常会让整轮调度失败 |

实现放在 `storage.db.PublicDataCoverage`：**SQL 集中一处**，日期列差异（`bars.d` 是 epoch day，
其余是 ISO 文本）在这一层吃掉，调用方只看到 `LocalDate`。

**两处值得记的细节**：

- `QUOTE` 只数普通行集（`is_index = 0`）—— 指数与股票是两组行，混在一起会让"覆盖多少只"失真；
- `PreCondition` 的数据指纹改成读端口后，那四个 `SELECT` 与两个私有辅助方法（`count`/`scalar`）一并删掉，
  它现在只表达"哪些事实进指纹"，不再关心怎么查。

**测试**：装了两条边界 ——（1）五个库都没建时全部返回空覆盖且**不抛**；
（2）`bars.d` 的 epoch day 被正确转成 `LocalDate`，且指数行集不计入。
反向验证：把 SQL 里的表名改成 `bars_typo` → 测试立刻红 → 恢复 → 绿。

### P1 端口化：8 条"绕过已存在端口"收口（2026-11-10）

**债务 11 → 3。** 这一步的关键发现是：**很多"端口不够用"其实是端口只建了一半**。

| 文件 | 原来 | 现在 |
|---|---|---|
| `PortfolioAbility` / `LedgerBackfill` / `MarketQuoteHandlers` | `KlineStore` | `KlineReadPort`（已存在，只是没人用） |
| `MarketDataHandlers` | `KlineStore` + `SectorCache` | 读走 `KlineReadPort`；断点/指数覆盖走**新增** `KlineMaintenancePort` |
| `StrategyHealthService` | `PrecomputedFactorStore.latestAvailableDate` | `FactorStorePort`（方法本来就在） |
| `AnalysisCnDiagnosisHandlers` | 注入 `FinDataStore` | **死依赖**：注入后一次都没调用，直接删掉 |
| `PlaybookGenerator` / `PlaybookHandlers` | `PlaybookStore`（读+写全用） | 新增 `PlaybookLifecyclePort`（候选/验证/激活/退役），读端口 `PlaybookPort` 保持"只读"不变 |

**三处"端口只建了一半"的证据**：

- `SectorPort` 只有 `latestDate`（体检用），没有 `query`（取一段板块序列）→ 取数的人只能绕过端口。
  补 `query` 时还发现 `SectorDay`/`SectorEntry` 是 `SectorCache` 的**嵌套 record**，
  端口引用不到 → 提升为 `storage.model` 值类型。
- `PlaybookPort` 只有 `activeLines`，并且**注释明确写着"只暴露读"**（分析师写心法等于自己给自己发奖状）。
  所以写的一侧不能硬塞进读端口，而是开 `PlaybookLifecyclePort` —— 两个形状各自完整的端口。
- `SectorCache` 里还长着 `computeHeat`/`findHottest`/`HeatScore` 这类**算法**，
  于是 HTTP 端点为了算热度得 import 存储实现。已搬到 `market.derive.SectorHeat`（纯搬移，口径未改）。

**顺带纠正的语义**：`KlineStore` 有个 `query(code, from, to)` 重载默认 CN/DAILY，
端口要求显式给市场与周期 —— 迁移时把两处调用点写明白了。**隐式默认在市场维度上是危险的**。

### 端口化债务清零：22 → 0 的全过程（2026-11-10）

一句话概括这条线：**根因是归属错了，不是抽象缺了** —— 先归位，抽象才收得动。

| 阶段 | 债务 | 做了什么 | 为什么这一步是这一步 |
|---|---|---|---|
| 起点 | **22** | `abilities` 9 个 / `app` 13 个文件直连 `storage.db` | 分层后上两层比中间层还松（quant/assess 早已端口化） |
| 分层收尾 | **20** | `DataRefreshService`、`ScheduledTasks` 归位后不再直连 | 顺手降的，不是专项 |
| `ledger` 切出 | **15** | 5 个文件改依赖 `ledger` 而非 `storage.db`（诊断落库、账本回填、回测账本、失效接口） | **不是靠抽端口**，是把业务 store 放回它该在的模块 |
| `ScheduleStore` 归位 | **12** | 三个调度类不再 import storage.db；store 自身只碰基础设施句柄 | 私有 store 跟消费者走（已在棘轮口径里排除 `AccountDatabases`/`WriteGate`） |
| **P0** 写闸 | **11** | `truncateAll`/`truncateTech` 补端口 + 过 `WriteGate` | 唯一一条**能删数据**的路径，排在所有一致性工作之前 |
| **P1** 端口绕过 | **3** | 8 个文件切到已存在的端口；补全 3 个"只建一半"的端口 | 抽象早就付过成本，绕过它等于让它变成装饰品 |
| **P2** 手写 SQL | **1** | `DataCoverage`/`PreCondition` 的 8 条 SELECT 收进 `DataCoveragePort` | 这条不是绕过端口，是绕过整个存储层：schema 改名编译器不报 |
| **P3** 简报归位 | **0** | `DailyBriefing` 三处依赖各归各位，删掉一个死方法 | 它不需要新端口 —— 其中两处本来就有端口 |

**三件值得记住的事**：

1. **"端口不够用"十次里有三次是"端口只建了一半"**：`SectorPort` 只有 `latestDate`、
   `PlaybookPort` 只有 `activeLines`、`AnnouncementPort` 只有 `latestDate` ——
   建端口时只想到了一个消费者，取数的那一侧只能绕过端口。现在的做法是：
   **按消费者两侧各建一个形状完整的端口**（读 / 写、体检 / 取数），而不是往一个接口里塞。
2. **归位比抽象便宜且更根治**：`ledger` 与 `ScheduleStore` 两批一共降了 8 条，
   一条端口都没抽 —— 把 store 放回它该在的模块，依赖自己就消失了。
3. **零容忍比棘轮更省心**：基线清空后，`port-debt.txt` 只剩"豁免登记"一个用途，
   不再需要每次减债后同步行号。代价是文件被移动/改名到 abilities/app 时会误报一次（已在守卫表注明）。

**当前状态**：`scripts/port-debt.txt` 为空文件；守卫从"新增即红"切成"一条都不允许"，
反向验证过（造一个 `import ...storage.db.FinDataStore` 的文件 → 立刻红 → 删掉 → 绿）。

### P0 端口化：清库路径补上写闸（2026-11-10）

12 条端口化债务的第一批，唯一一条**正确性风险**而非一致性问题：

`POST /api/precompute/reset` 与 `/reset/tech` 直接调 `PrecomputedFactorStore.truncateAll()` /
`truncateTech()` —— **一次清两张公开库表，而且既绕过端口、也绕过写闸**。
其余所有写路径都过 `WriteGate`，唯独这条没有；清库能成功这件事本身就是证据。

**改法**（不是"把实现换成端口"那么简单）：

| 动作 | 理由 |
|---|---|
| 新增 `FactorMaintenancePort`（`truncateAll`/`truncateTech`） | **不合进读端口** `FactorStorePort`：读端口服务"用因子算分"的人，语义是取数；把删数塞进去等于宣布"每个读者也可能清库" |
| 实现里两个方法都过 `WriteGate.shared().write(...)` | 清表也是写；此前它是唯一例外 |
| handler 改吃端口 | HTTP 层只表达"我要重置"，不碰实现 |
| 加**行为式**测试 | 另一线程占住写闸 → 截断必须被挡住；放行后才完成。只断言"实现了某接口"证明不了代码真进了闸 |

**反向验证**：把 `WriteGate` 包装去掉 → 测试立刻红（`写闸被占时，截断不能完成`）→ 恢复 → 绿。

**债务 12 → 11。**

### 判据：私有 store 跟消费者走，共享 store 独立成叶子（2026-11-10）

这条是从 `ledger` / `ScheduleStore` / `PlaybookStore` 三个案例里提炼的，**三条约束缺一不可**：

| 约束 | 为什么 |
|---|---|
| **判据是「变更理由是否相同」，不是「谁在用」** | 消费者唯一是必要条件，不是充分条件。表结构由数据模型驱动时，即便只有一个消费者也不是私有 |
| **只许上移、不许下移** | 私有 store 跟着消费者往上层走是安全的；一旦出现第二消费者就变共享叶子（走 `ledger` 那条路），绝不能为了让下层用到而向下搬 |
| **store 可以搬家，`schema` 不能散** | 表的 DDL 永远只有一处（`storage/.../db/schema/*/*.sql`）。这是账户库与公开库能被审计的前提 |

**三个案例的落点**：

| store | 消费者 | 结论 |
|---|---|---|
| `AttributionStore` | assess / abilities / app（三层） | 共享 → 独立模块 `ledger` |
| `ScheduleStore` | app 调度器（唯一） | 私有 → 跟消费者进 app |
| `PlaybookStore` | abilities 生成 + app 接口（两层两个） | **共享但还没到拆模块的程度** → 留 storage，类注释里标明"共享叶子，勿随消费者移动"，等第三个消费者或它自己长出独立变更理由再拆 |

顺带把「schema 唯一来源」那条断言验证到位了：它此前只在公开库表上反向验证过，
本次用账户库表（`schedule`）再验一次 —— 确实拦得住（注解里原本写着"公开库表"，
已改成"公开库与账户库都算"，因为 `db/schema/*/*.sql` 两个目录都覆盖）。

### ScheduleStore 归位 app（2026-11-10）

同一个判据的续：`ScheduleStore`（定时任务，297 行）的**唯一消费者是 app 的调度器**
（`ScheduleService`/`ScheduleRunner`/`ScheduleLoop`/`ScheduleManager`），
它不是被多层共享的叶子，而是 app 私有存储 —— 私有 store 跟着消费者走。

搬到 `com.jujin.agent.scheduler`，测试随行。

**棘轮口径也顺手收紧了一处**（这次搬家暴露的误判）：债务计量的是"上层绕过端口
**读写别人的表**"，而 `AccountDatabases`（按账户开库的句柄）与 `WriteGate`（写闸）
是**存储基础设施**，不是某张表的实现 —— 一个住在 app 的私有 store 必须用它开自己的库。
把它们算作债务，会把"正确的归属"判成"新增泄漏"。现在只认 `storage.db` 里
**除这两个之外**的导入，并反向验证过（造一个 import `KlineStore` 的文件 → 立刻红）。

**债务 15 → 12**（三个调度类不再 import `storage.db`；搬过去的 `ScheduleStore` 自身
只 import 基础设施句柄，不计入）。

### ledger 独立：业务 store 不该住在存储层（2026-11-10）

`storage` 的章程是「表结构 / 迁移 / 读写 / 三个根」——**基础设施**。
但 `AttributionStore`（决策账本 + 归因，823 行）住在它里面，而它的变更理由是
**业务口径**：T+N 回填怎么算、胜率怎么统计、归因维度怎么记。改这个和改一张表的 DDL
是完全不同的两件事，却共享同一个 artifact。

现在独立成 `jujin-agent-ledger` ↔ `com.jujin.agent.ledger`，依赖 `storage`，
被 `assess`（诊断落库）、`abilities`（账本回填/统计）、`app`（回测账本、维护接口）消费。

**连带处理的三处耦合**（都是"同包所以不用 import"的隐藏依赖，搬家时才现形）：

| 位置 | 原来怎么耦合 | 现在 |
|---|---|---|
| `PlaybookStore`(storage) | 借 `AttributionStore.DEFAULT_ACCOUNT` 常量 | 直接用 `AccountContext.LOCAL_ID`（常量本就属于账户层） |
| `LegacyAccountMigration`(storage) | 方法签名收 `AttributionStore` | 随账本迁到 ledger（它就是搬账本行的工具） |
| `AccountSchemaMigrationTest` / `InvalidationKindsTest`(storage 测试) | 通过账本 store 测账户库 schema、测账本解析函数 | 随被测代码迁到 ledger |

**装配从 `StorageWiring` 挪到 `LedgerWiring`（app）**：同一个实现注册三个面孔 ——
写端口 `AttributionPort`、读端口 `DecisionHistoryPort`、以及类本身（统计查询）。
写端口仍然**只写**，"谁在写账本"只有一处。

**收益是可测的**：端口化债务棘轮从 **20 条降到 15 条**（5 个文件不再 import `storage.db`，
它们改为依赖 `ledger`）。注意这不是靠"抽端口"降的，而是靠**把业务 store 放回它该在的模块** ——
债务的根因本来就是归属错了。

### 五道守卫：查什么、什么时候会误报（2026-11-10）

**这张表是唯一一份**（README 只列名单并指到这里）。加"误报边界"这一列的理由很具体：
本项目已经栽过一次——用"类名是否出现在文件里"判包级环，把 `{@link X}` 和错误文案
一起算了进去，得出"18 个类必须抽接口"的错误结论，照着抽接口会白改一大片。
**知道一条断言什么时候不可信，才知道什么时候该信它**；碰到红先查这一列，别改代码迁就脚本。

| 守卫 | 查什么 | 什么时候会误报 / 漏报 |
|---|---|---|
| `check-retired.sh` | 退场符号黑名单不得复活（`ChatAgent`、`IntentClassifier`、`ChatMemory`、旧命名空间 `com.jujin.agent.support.*`…）；模块依赖方向（`storage` 不得依赖任何上层、`judgment` 不得依赖 assess/abilities/harness/app 等 12 个方向、`harness` 主源码不得出现 `assess` 全限定名、`app` 不得依赖 `cli`、`abilities`/`harness` 不得依赖 `web`）；回测编排唯一落点；公开库表只许由 `db/schema/*.sql` 建 | 判据是「行首是否为注释」：块注释续行（`*`）与单行 `/** … */` 能排除，但**代码行尾注释**和**字符串字面量里的全限定名**会被算成"还在用" → 误报；反向依赖用前缀匹配（`import com.jujin.agent.<模块>`），将来出现同前缀的别的包会被误判 |
| `check-deps.sh` | 内部模块之间：pom 声明的 compile / test 依赖 ↔ 主源码 / 测试源码的实际引用，两个方向都查（用了没声明、声明了没用） | 靠 `jujin-agent-<名>` ↔ `com.jujin.agent.<名>` 对应；**共用包名的模块认不出**（`storage` 与 `data` 都在 `com.jujin.agent.market.*`，所以前者不进 `MODULES`，那条边界交给 Maven 的模块环）；反射/字符串取类名 → 漏报 |
| `check-cycles.sh` | 全仓任意两个包不得互相 `import`；父子包（`a` 与 `a.b`）不计 | 只认 `import`：**直接用全限定名**（不 import）的互引漏报；嵌套类 `import a.B.C` 会被截成包 `a.B`（幽灵节点），恰好成环时误报；`import static` 不匹配 → 漏报 |
| `check-packages.sh` | 七条：①`quant` 包依赖是 DAG；②`quant`/`assess` 不得直连 `storage.db`；③`data` 契约面（`port`/`model`/`spi`）不得反向依赖 `db`/`adapter`/`web`；④**端口化债务零容忍**（`abilities`/`app` 直连 `storage.db` 的文件清单，基线已清空 → 一条都不允许）；⑤长活唯一落点（`full(` 只在 RunService、abilities 不得裸建线程）；⑥runtime 不得依赖 effects；⑦提示词唯一装配点（`PromptRules` 只在 `assess/render`，且 `analyst/debate/manager/render` 各自必须有 `SystemPrompts` 调用点） | 按**文件路径**比对：基线为空时，文件改名/移动到 abilities/app 会被判成「新增直连」→ 误报，需在 `scripts/port-debt.txt` 里登记豁免；`AccountDatabases`/`WriteGate` 两个基础设施句柄不算债务；⑥用 `new Thread(` **字符串**匹配 → 想裸建线程时换个写法（`Thread.ofPlatform()`）就不报，靠代码评审兜；⑦对"提示词"的判定是"用不用 `PromptRules`"，绕过它自己拼一段不带纪律块的 system 字符串查不出来 |
| `check-unused-deps.sh` | 外部依赖：pom 里声明了、本模块 main+test 一处代码引用都没有 → 红；**没登记的外部依赖也红** | 反射 / SPI（`META-INF/services`）/ JDBC 驱动这类源码里永远没有 `import` 的库会误报 → 在 `scripts/deps-packages.txt` 标 `runtime`；只提供资源、只做注解处理的包同理。口径细节与白名单维护见下文「外部依赖：pom 里声明 ≠ 真在用」 |

**共同的漏报面**：五道守卫全是静态 grep 家族，盲区是同一个——**名字到运行时才解析的东西**。
单独成节，见下面「静态断言管不到的地方」。

### 静态断言管不到的地方（2026-11-10）

五道守卫都靠读源码文本。凡是**名字只在运行时才解析**的引用，它们一律看不见：

| 盲区 | 具体形态 | 静态断言为什么看不见 |
|---|---|---|
| 反射 | `Class.forName("…")`、`getMethod("…")`、按字符串拼类名 | 名字是字符串，变个拼法就匹配不上 |
| JDBC 驱动 | `DriverManager` 按 `jdbc:sqlite:` / `jdbc:h2:` 找 `META-INF/services/java.sql.Driver` | 源码里没有 import，删了要到连接时才炸 `No suitable driver` |
| 容器装配 | `@Inject` 构造器解析、`@Inject List<T>` 扩展点的注册与计数 | grep 只能看到"注册点"，看不到"是否被解析成功、绑了几个" |
| 配置引用 | `config.json` / properties / SQL 里写的类名与表名 | 名字在配置里，不在代码里 |

**运行期怎么兜底**（按"发现问题要多久"排序，越靠前越该跑）：

1. **`ContainerWiringTest`（在 `verify` 里）** —— 真启一次应用
   （`FreewayApp.create(...).start()`），取 `TurnRunner` / `TurnFactory` / `DigestSupport` /
   `TurnQueue` 等关键 bean（DI 错误在这里抛），再发一个请求到 `/api/sessions` 断言 200
   （证明真的在服务，而不是"注册了但起不来"）。约 8 秒，离线跑。
   **这是唯一能证明"装配真的成立"的测试** —— 单测直接 `new`，永远不走 DI。
   已经抓到过真实问题：`PmProfile` 没绑定时容器起不来（`MissingBindingException`）、
   `@Symbol` 与 `@Inject` 混用。
2. **`ModuleAssemblyShapeTest`** —— 装配的**形状**断言：逐个扩展点断言数量
   （能力、分析师、策略插件、数据源适配器、`TopicCache`、`FlowDriver` 与拦截器链）。
   反射式注册没有 import 可查，**数数量是唯一可靠的检查**；少一个或多一个都红。
3. **真库往返测试** —— `storage` 的测试开真 SQLite 文件：驱动丢失、schema 不一致
   会当场失败；H2 只在迁移工具的测试里开（旧 `.mv.db` 专用）。
4. **`DataL0Check`（结构不变量）** —— OHLC 关系、单位、日期、主键。定时任务与手工检查
   用的是**同一份 Java 判据**，不是另写一套 SQL 脚本（两套实现必然漂移）。
   它能证明"数据没被写坏"，**不能**证明"数值等于上游"—— 那是 L2（`BarsUpstreamCheck`）的事。
5. **启动日志与启动守卫** —— 第一行 `[layout] home=… app=… data=…` 把三个根的实际取值打出来
   （排查路径问题先看它）；`BuildFreshness.enforce()` 在 `AgentApp.main` 的第 -1 步执行，
   jar 比源码旧就拒绝启动。这两条都是"配置/打包"类错误的最后一道网。

**判据**：改了 **DI / 模块装配 / 启动钩子 / 驱动 / 配置键** 中的任何一样，
`mvn verify` 绿**不算验证过** —— 必须看启动守卫跑没跑、以及真实启动一次。

### 外部依赖：pom 里声明 ≠ 真在用（2026-11-10）

**为此新增了一条窄口径断言**（`scripts/check-unused-deps.sh`，绑 `verify`）：pom 里声明了、
本模块 **main+test 一处都没用到**的外部依赖报红。

#### 口径（刻意收窄，宁少报不多报）

| 查什么 | 不查什么 | 为什么 |
|---|---|---|
| 外部依赖（非 `jujin-agent-*`） | 内部模块 | 内部归 `check-deps.sh`，两边重复没意义 |
| **main 与 test 合起来**都用不到 | 只在 main 里用不到 | 只在测试里用的库（h2 驱动、junit）是正当依赖 |
| 剔除注释与字符串后的**代码引用** | 注释/字面量里提到的库名 | 注释不是依赖 |
| 包前缀（全限定名也算） | 只看 `import` 行 | `data` 用的正是 `com.jujin.freeway.db.PoolConfig.defaults(...)`，只认 import 会**误杀** |

反向验证过两条分支：塞未登记依赖 → 报"未登记"；塞登记了但没用的（jsoup）→ 报"声明了却不用"。
首次运行立刻抓出两处陈年残留：`storage` 声明了 `pinyin4j` 与 `caffeine`
（两者都是 `data` 在用），跟着上次拆模块被复制了过来 —— 已摘除。

#### 白名单怎么维护（`scripts/deps-packages.txt`）

格式一行一个：`<artifactId> <包前缀[,前缀]>`，或 `<artifactId> runtime`。

**加一个新第三方依赖时**：

1. pom 里声明（版本走根 `dependencyManagement` 就只写 groupId/artifactId）；
2. 往表里补一行包前缀。不确定就**先跑一次脚本** —— 报"未登记"说明缺这一行，
   报"声明了却不用"说明前缀写错了；
3. 若这个库**源码里永远不会有 import**（SPI、JDBC 驱动、反射/服务加载器按名字找类），
   写 `runtime`。写成包前缀一定会误报，因为它压根不进源码。

**报红时的三种处置**（先判断，别急着删依赖）：

| 报什么 | 含义 | 处置 |
|---|---|---|
| `声明了 'X'，但本模块一处都没用到` | 真残留（拆模块、换库的遗迹） | 从 pom 删；确属运行期发现就改标 `runtime` |
| `外部依赖 'X' 未登记` | 新依赖没进表 | 补一行前缀 |
| 代码里明明在用却红 | 用法绕过了 import（反射按字符串取类名、SPI 声明在 `META-INF/services`） | 标 `runtime`，并在 pom 该依赖上写一行注释说明为什么 |

`sqlite-jdbc` / `h2` 就是 `runtime` 类的样本：驱动由 `DriverManager` 按 URL 前缀
（`jdbc:sqlite:` / `jdbc:h2:`）加载，源码里一处 import 都没有，删了要到**运行期**
才炸 `No suitable driver` —— 这也正是这条断言不能只数 import 的原因。

**依赖残留（2026-11-10 清掉）**：`h2` 曾在根 `dependencyManagement`、`storage`、`data`
三处声明，但三个模块的**主源码一处 `org.h2` 都没有** —— 退役后没跟着摘掉。
根因是 `check-deps.sh` 只比"内部模块声明 ↔ 内部 import"，外部库没人管。
清理后：只有 `jujin-agent-app` 以 **test** 作用域声明它（唯一消费者是
`migration/H2ToSqliteMigrator` 及其测试，读旧 `.mv.db`），版本就地写在那里、不再统一管。
**效果可测量**：shaded jar 里 `org/h2` 条目从有到 0，成品 jar **19.1 → 16.0 MB**。

> 附带一条构建坑：只改 pom 依赖、不改源码时，`mvn verify` 会显示
> `Nothing to compile - all classes are up to date`，紧接着 testCompile 按"changed dependency"
> 全量重编却看不见同模块的 main 产物，报一片"找不到符号"。`mvn clean verify` 即恢复 ——
> 这不是代码错了，是增量编译的状态失效。第 2 条约束里说的"要准数就 clean"同理。
>
> **clean 也不是百分百**：2026-11-10 有一次 `clean verify` 在 storage 的 testCompile
> 报 `NoSuchFileException`（说刚编好的 `.class` 不存在），同一条命令重跑就绿；
> 单模块 `-pl ... -am` 编译不复现。遇到这类先原样重跑一次再排查，别急着改代码 ——
> 对着一个 flaky 的编译状态改源码，是最容易改坏东西的路径。

**顺带修掉的两个问题**：

1. `bin/backend.sh` 的模块清单早就过期了 —— 还列着已不存在的 `jujin-agent-script`，
   又漏了上次拆出来的 `jujin-agent-storage`。这两行一执行就 `mvn -pl` 失败。
2. `check-deps.sh` **不能**把 `storage` 放进 `MODULES`：它和 `data` 共用
   `com.jujin.agent.market.*` 包名（拆包不拆命名空间），前缀判定会把它自己当成
   "引用了 data 却没声明"。这条边界交给 Maven（模块环直接编译失败），脚本里已注明。

### 模型调用的两处等待都加上限（2026-11-11）

**先纠正一次误判**：当天早些时候我以为"旧实例卡住、整条诊断没下文"。复核后**没有这回事**——

- 日志里 `基本面` 13:06:23 开始、**13:07:01 完成（38188 ms）**，经理 13:07:01.257 紧接着开跑；
- 那条"没有 `Starting diagnosis` 的第二个请求"也**不存在**：两次 Playwright 进程里，第一个
  在 `page.goto` 阶段就被杀（输出 `Target page…closed`，从没点过诊股），第二个就是产生那条
  日志的进程本身。整份日志里 `Starting diagnosis for 600025` 只有 **1 条**。

误判来自两件事：把两个浏览器进程当成了两次请求，以及**过早读日志**（应用日志走异步 flush，
我 `tail` 的那一屏只是当时的最新几行）。教训很具体：**判断"有没有下文"要看最终日志，
不能看某一刻的 tail；判断"请求有没有发出"要看客户端网络事件，不能靠猜。**

**但两处无上限等待是真的**，与那次误读无关，属于同一类"静默等下去"：

1. `chatStructured` 内部阶梯（空内容最多 3 次 × 每次 150s）× 分析师级 `maxAttempts`
   （基本面 = 3）—— 最坏 ~22 分钟才出失败；
2. 全局并发槽位 `Semaphore.acquire()` —— **无上限**。8 个槽位若被挂死的调用占满，
   后续每个调用都在原地排队，日志里只有开始、没有失败。

**改法（保留）**

| 位置 | 旧 | 新 |
|---|---|---|
| `AnalystBase.callWithinBudget` | 调用线程上直接跑 | 一次会话（含重试）跑在虚拟线程，`get(LLM_ANALYST_TIMEOUT_SECONDS=240s)`；超时 `cancel(true)` + 按缺失处理（降级文案 + error 锚点 → SSE error 事件），管线继续 |
| `LlmClientDefault.acquirePermit` | `acquire()` / `acquireUninterruptibly()` | `tryAcquire(60s)`，等不到抛 `IOException`（流式与非流式同一处） |

细节：`SESSION_CTX` 显式带进工作线程、`REFUSAL_CTX` 复制回调用线程（不搬它，拒答会退化成
"解析失败"）；节点输出的写点仍只在调用线程，避免"工作线程还在跑、主线程已经写了降级结果"。

**这次调查真正留下的东西**：SSE 诊断入口加了一行日志 ——
`SSE 诊断请求到达 CN 600026 mode=full style=value`（US/HK 走共用的 `streamDiagnosis`，同样加）。
以后再遇到"没有 `Starting diagnosis`"，这一行直接回答**请求到没到服务端**：
有它 = 卡在管线里（现在还会被预算剪断并留下 `LLM 超时`）；没有它 = 浏览器没发或没连上。

**验证**

- `AnalystBudgetTest`（2 例）：预算 1s，挂住的调用必须返回、按失败记录、错误串写明"超时"、
  工作线程**确实被打断**；`LlmConcurrencyWaitTest`：占满槽位 → 1s 内拿到明确错误。
- 反向验证：`get(budget)` 换成 3600s、`tryAcquire` 换回 `acquire()` → 三条测试全红，恢复即绿。
- 守卫 ⑬（`check-packages.sh`）：无上限等待出现即红；并校验 `tryAcquire` 与
  `future.get(budgetSeconds()` 扫得到（防断言扫空）。破坏 → 红 → 恢复 → 绿。
- 桩 e2e：预算压到 20s，挂住的 `基本面` 23.9s 被放弃并写出 error 事件，整条请求 25.1s 结束；
  另做了"并发第二个诊断"与"杀掉客户端再接一个"两组探针，都能正常开始 —— 与上面的复核一致。

### agent 模式最小切片：入口交给 PM（2026-11-11）

**要验证的问题**：节点都在那儿，能不能让 PM 自己决定"找谁问什么"，最后写出同一份报告？
DAG 原样保留作为"固定顺序 + 结构化输出"的那一档。

**切片范围**（`mode=agent`，只做 CN 的 SSE 入口）：

| 件 | 实现 | 说明 |
|---|---|---|
| 数据 | 复用 `DataAssembler.accept(ctx, null)` | 与 DAG 同一份数据口径，否则两种模式没法对照 |
| 找谁 | `run_analyst(role)` + `ask_analyst(role, question)` | `run_analyst` = **完整跑一遍该维度**（写进 ctx，命中当日缓存则近乎免费）；`ask_analyst` = 定向追问，预算独立 |
| 其他工具 | 直接复用 `ResearchManager.toolsFor(...)` | search_news / get_fund_flow / deepen_data / ask_analyst，同一套 schema 与敏感度 |
| 循环 | `AgentLoop(8 轮, 4 次/轮)` | 审批沿用经理那条"无人值守"策略 |
| 账本 | `pm_consult` 事件 + 日志 | **问了谁、跳了谁**必须看得见 —— 否则"2 个维度就下结论"无从判断 |
| 结果 | `PmOutput.commit` + `ResultAssembler.build` | 与 DAG 的 PM 同一套护栏：仓位压风格上限、看多零仓降级、数值 clamp |
| 缓存 | **不查也不写** | agent 过程不可复现，命中缓存等于把上次的探索当成这次的结论；也不进 `DiagnosisStore` |

**跑通的两只票**（真模型，2026-11-11 下午）：

| | 600026 中远海能 | 600027 华电国际 |
|---|---|---|
| 咨询了谁 | 技术/基本面/新闻/情绪（跳过政策、游资、解禁，理由写在结论里） | 基本面/新闻/情绪/政策/技术（跳过解禁） |
| 决策 | HOLD 64% 仓位 0 | HOLD 62% 仓位 0 |
| 耗时 | 35s（分析师全部命中 DAG 当日缓存） | 103s（5 个维度现场跑） |
| 决策层用量 | 3 次模型调用 / ~7.0k tokens | 8 次 / ~16.6k tokens |

**与同一天 DAG 的对照（600026）**：DAG 跑出 **BUY 57% 仓位 5%**，理由主要来自
观察员的量价结构（量比 0.55x、贴支撑缩量）与辩论中对"周期顶 vs 底部"的裁决；
agent 跑出 **HOLD 64% 仓位 0**，理由同样引用了同一批分析师结论，但把"安全边际 12–17%
不够"读成不建仓，也没有"观察员"这类横向证据可用。**分歧点不在数据，在证据组织方式** ——
DAG 的辩论/观察员会生产 DAG 之外的新论点，而 agent 只能问已有角色。这正好是 B 档的边界。

**顺带修掉的真 bug**：`DiagnosisEvent.analystReportsToJson` 用 `Map.of(...)` 拼分析师列表，
`summary == null` 直接 NPE —— agent 模式首跑（只问了 4 个维度）整个 `result` 事件发不出去，
客户端看到"跑完了但没有结果"。DAG 里 7 位分析师总有降级文案，这条路径一直被掩盖。
已改成容 null，并加 `DiagnosisEventResultTest`。

**架构约束**：`AgentDiagnosis` 同时依赖 `node`（采集/装配）与 `manager`（工具面），
放在任何一个包里都会造包级环（`check-cycles.sh` 当场红），所以单开 `assess.agent`；
工具构造器下沉到 `core.ToolSpecs`（两份实现必然漂移），`toolsFor` / `TOOL_APPROVAL`
提升为 public（agent 与 manager 共用同一条策略，不是复制）。

#### 追加：PM 能自己上网查（2026-11-11）

参照 Cindy 的两条产品规则：**Agent 与用户同权**（能力全面放开，限制放在权限维度）与
**不为"更安全"降级原生体验**。落到这里就是：PM 能用的信息工具，不该由 assess 预先筛掉。

- `AgentDiagnosis.diagnose(..., Consumer<ToolRegistry> extraTools)`：额外工具面由**装配层**注入；
  SSE 处理器把 `WebAbility`（`web_search` / `web_fetch` / `doc_search`，与对话里的 agent 同一套）
  注册进去。assess 不认识 abilities/content，给不给是装配决策。
- 提示词加了一节 **RESEARCH FIRST — optional, and yours to decide**：简报够用就别查
  （一次往返没有收益就是成本）；有疑问先查事实再决定问谁；"搜索未配置"不等于"没有这条新闻"。
- `AgentLoop` 的 sink 从空实现改成**工具调用日志**（`[agent tool] name → ok/failed`）——
  首版跑完只知道"6 次工具调用"，说不出是哪六个。

实跑（601169 北京银行，48s / 3 轮 / 6 次工具）：PM 选了 4 次咨询 + `get_fund_flow` + `deepen_data`，
**没有用** web 工具 —— 简报足够时不查，这正是"自主"要保留的判断。
另测 `web_fetch(siteId=bing, q=…)` 可用（HTTP 200 / 1508 字），即没有 `WEBSEARCH_PROVIDER`
时仍有可走的路；`web_search` 在 provider=none 时会明确回"未配置 + 替代路径"，不静默空。

#### 追加：`web_search` 没有 key 时用内置 Bing 兜底（2026-11-11）

原先 `WEBSEARCH_PROVIDER=none` 时 `web_search` 直接回"未配置"，等于把**付费凭据**当成
**能力开关** —— 而仓库里本来还有一条零 key 的路（站点配方 + 正文抽取，2026-11-10 实测 bing 能拿到正文）。

- `WebAbility.siteSearchFallback(term)`：provider 未配置 → 按内置 `bing` 配方抓搜索页；
  结果带上固定开头 `【未配置搜索 API…改用内置 Bing 搜索页】` + 噪声提示 + "要结构化结果怎么配"，
  并 materialize 进语料（`doc_search` 可复核）；
- **配了 provider 就不兜底**：鉴权/限流失败照样如实报错，不在背后换一条质量更差的路
  （与 cindy 的"不做跨 Provider fallback"一致）；
- 工具说明同步更新（模型知道兜底存在、知道噪声）。

配置位置（`WebSearch` 的 `@Symbol`）：`~/.jujin-agent/config.json` 里写
`"WEBSEARCH_PROVIDER": "tavily"` / `"WEBSEARCH_API_KEY": "..."`；或环境变量
`WEBSEARCH_PROVIDER` / `WEBSEARCH_API_KEY`（优先级更高），`-D` 系统属性最高。
值是构造期注入，**改完要重启**。

验证：`WebAbilityTest` 三个新例（未配置→走兜底并说明、无站点→给替代工具、配了 provider→不掺兜底），
另用真网络跑了一次 `web_search(q=北京银行 601169 最新公告)`：200 / 1508 字，
页面标题与正文都拿到了 —— 但**明显夹带导航与不相关结果**（"北京市"词条），
这就是"零 key 换来的质量"，是这条兜底的已知边界。

### 信息获取的整体设计（2026-11-11）

接搜索 provider 时暴露的真问题：**每接一个源就改一次工具**，且"RAG 算哪类数据源"没有答案。
设计文档：`docs/information-acquisition-design.md`。三条结论：

1. **来源只有两类**（Web / Local）；**RAG 不是第三类来源，是"取用方式"**（keyword / structured /
   fetch / vector），所以它落在 `Corpus + Retriever`，藏在一个 `LocalCorpusSource` 后面；
2. 统一契约 `EvidenceSource → Evidence(uri, dated, fetchedAt, …)`，四条不变量：失败必须分类
   （EMPTY≠NOT_CONFIGURED≠AUTH/RATE_LIMIT）、证据带出处与日期、`asOf` 前视过滤在网关统一做、缓存键显式；
3. DeepSeek 的 `POST /v1/tools/search` 与 `/v1/tools/fetch`（2026-10 上线，同 key、按成功请求计费）
   接成 `SearchProvider` 的第四个实现 + fetch 的第二条通道 —— **不是新工具**，配置项不新增。

落地分 P0–P3（契约与适配器 → DeepSeek provider → 证据编号 → RAG），每步可独立上线。
本仓库没有 DeepSeek key（LLM 指向别家），P1 的真调用验证要等有 key 时再做，先以桩测钉住三种失败。

### DeepSeek 搜索/抓取 + 证据契约（2026-11-11）

按 `docs/information-acquisition-design.md` 落地前两步：

- **P1 DeepSeek**：`DeepSeekSearchProvider`（`POST /v1/tools/search`，summary 优先于 snippet、
  date 解析成日期、rerank_score 作分数）+ `DeepSeekFetchProvider`（`POST /v1/tools/fetch`，
  自己过一遍 SsrfGuard）+ `FetchChannel`（`WEBFETCH_PROVIDER=local|deepseek`，配了 deepseek
  但没 key 时回退本地并 WARN）。配置不新增：`WEBSEARCH_PROVIDER=deepseek`，key 回退 `DEEPSEEK_API_KEY`；
- **P0 契约**：`storage.evidence`（Evidence/Query/Scope/Result/Source/Status + Gateway），
  `content.evidence` 三个适配器（web 搜索 / 抓页 / 本地语料）。网关统一做 asOf 前视过滤与
  "未配置"判定；RAG 落在 `LocalCorpusSource`（今天关键字，换向量不动契约）。

守卫抓到一个真问题：`content` 用了 `runtime.core.Sensitivity/CostTier` 却没在 pom 声明
（靠传递依赖编译）—— `check-deps.sh` 当场红，已补 compile scope。

1449 个测试全绿，五道守卫全绿。余项：market/memory 适配器、工具改经网关、P2/P3。

### 工具改经网关：P0 契约的真实调用验证（2026-11-11）

`web_search` / `web_fetch` / `doc_search` 三个工具不再各自直连 `WebSearch` / `FetchChannel` /
`DocSearchStore`，一律走 `EvidenceGateway.retrieve(...)`（行为不变，只换实现路径）：

- 未配置的判定在网关（`NOT_CONFIGURED`）→ `web_search` 据此触发 bing 兜底；
- 鉴权/限流/超时/空/正文可疑**各自措辞**（网关给枚举，工具给句子）；
- `doc_search` 的 from/to 经 `EvidenceQuery.structured` 传下去，`LocalCorpusSource` 用它过滤；
  Evidence.uri = 文档 id、note = 原文 URL、authority = 来源类型 —— 输出里两样都能看到。

**真实调用验证**（jshell + 真网络，非模拟）：构造三源网关（`web:search` / `web:fetch` / `local:docs`），
`web_search("中远海能 600026 公告")` 在 provider=none 下走 bing 兜底 → 经网关取回 1726 字并物化；
紧接着 `doc_search("中远海能")` 从本地语料命中同一条（uri=文档 id、原文=bing URL）；
`web_fetch("https://www.sse.com.cn/")` 经网关取回 2279 字。**Web 与 Local 两类来源在同一次会话里串起来了。**

1449 个测试全绿、五道守卫全绿。余项：证据编号（`[E1]` 进 prompt + 报告列来源）、RAG 向量检索。

### 证据编号：`[E#]` 进工具输出与提示词（2026-11-11，P2 第一步）

- 三个工具的输出现在给每条证据编号（`[E1]`、`[E2]`…），搜索/语料/抓页一致；
- PM 的提示词加一条纪律：**引用编号，不抄 URL；不得编造没有返回过的编号**；
- 编号目前**按单次工具响应**分配（`[E1]` 是"这次调用返回的第 1 条"）。跨诊断的全局编号
  （报告末尾"来源"清单）需要一份 run 级账本 —— 工具拿不到 run 上下文（`AbilityContext`
  只有身份与事件出口），下一步要么经 `EvidenceGateway` 的 run 级 ledger，要么让工具面
  从 `AgentDiagnosis` 注入账本。

验证：`WebAbilityTest` 断言搜索与语料输出都含 `[E1]`；1449 测试全绿、五道守卫全绿。

#### 配置键：搜索/抓取**独立**于 LLM 凭据（2026-11-11）

原先把 DeepSeek 的搜索/抓取挂在 `DEEPSEEK_API_KEY`（那是 `LLM_API_KEY` 的回退别名）上，
理由是"少配一个 key"。这个理由站不住：搜索与聊天**两笔账、两套权限** —— 混用会让"关掉搜索"
必须动 LLM 配置，换 LLM 厂家（比如现在指向别家）也会把搜索带停。

现在四个键各自独立，均支持 `-D` / env / `FREEWAY_` 前缀 / `config.json`，构造期注入（改完重启）：

| 键 | 用途 | 默认 |
|---|---|---|
| `WEBSEARCH_PROVIDER` | `none\|deepseek\|tavily\|brave` | `none` |
| `WEBSEARCH_API_KEY` | 搜索凭据 | 空 |
| `WEBSEARCH_BASE_URL` | deepseek 搜索网关 | `https://api.deepseek.com` |
| `WEBFETCH_PROVIDER` | `local\|deepseek` | `local` |
| `WEBFETCH_API_KEY` | 抓取凭据 | 空 |
| `WEBFETCH_BASE_URL` | deepseek 抓取网关 | `https://api.deepseek.com` |

不再有任何"回退到 LLM key"的分支；`WebSearchTest.deepseekSearchNeedsItsOwnKey` 钉住
"没配搜索 key 就是没就绪，且错误串指向正确的键"。`configuration.md` 补了 3.1 节。

#### DeepSeek 真实调用验证 + 摘要截断（2026-11-11 晚）

配好独立 key 后第一次真调用（`WEBSEARCH_PROVIDER=deepseek` / `WEBFETCH_PROVIDER=deepseek`）：

- 启动日志 `[websearch] provider=deepseek ready=true`、`[webfetch] channel=deepseek`；
- 搜索「贵州茅台 600519 2026年三季报 营收」→ 3 条真实结果，**日期与 rerank_score 都解析出来了**
  （2026-10-30 / 2.72 等），标题为"贵州茅台:贵州茅台2026年第三季度报告"这类站点前缀形式；
- 抓取 `https://www.sse.com.cn/` → HTTP 200、标题正常，但**正文只有 438 字**；同一 URL 走本地
  抓取是 2279 字 —— DeepSeek 的正文抽取对首页这类页面偏保守，抓具体公告页时应以实际效果为准；
- 工具层经网关输出 `[E1]` 编号、provider=deepseek，链路打通。

**顺带发现并修掉**：DeepSeek 的 `summary` 名义上 600–800 字，实测**可能是整篇正文**
（一条三季报把全文带回来了）。`Hits.fromDeepSeek` 现在把摘要截到 600 字（`MAX_SNIPPET_CHARS`），
全文交给 `web_fetch` 取 —— 否则一条搜索结果就能吃掉整个上下文。新增测试钉住截断。

**config.json 清理**：`http.connectTimeoutSec` 在源码里**没有任何读取点**（只在 `HttpGateway`
的 javadoc 里出现过），已从配置里删除（备份 `config.json.bak-20261111`）。其余键逐个核过都有消费者：
`LLM_*`（含 `LLM_BACKUP_URL` 的故障转移）、`WEBSEARCH_*`/`WEBFETCH_*`、`AGENT_INVEST_STYLE`
（QuantWiring）、`MEMORY_MAX_ENTRIES`、`INFOWAY_API_KEY`、`NOTIFY_WEBHOOK_URL`、`diagnosis.*`
（嵌套键会被拍平成 `DIAGNOSIS_DEBATE_COMPRESS` 这类别名）、`http.maxAttempts`/`http.retryBackoffMs`、
`freeway.http.server.port/host`。

#### P2 收口：run 级证据账本（2026-11-11）

- **账本**：`storage.evidence.EvidenceLedger` —— 编号在**网关**分配（`retrieve(..., ledger)`），
  跨工具调用连续（E1、E2…），全方法同步（工具可能并行跑在不同虚拟线程上）；
- **贯通**：`AgentDiagnosis` 每次诊断建一个账本，经 `extraTools` 交给装配层，
  `WebAbility.registerInto(reg, ledger)` 让三个工具都用它；`Evidence` 增加 `id` 字段（10 参构造保持兼容）；
- **落点**：结束时发一条 `pm_evidence`「证据来源」事件 + 日志（与 `pm_consult`「咨询轨迹」并列：
  一个答"看了什么"，一个答"问了谁"）；agent 模式本就不落报告文件，所以"报告列来源"落在这一事件上；
- **实跑（南京银行 601009，真模型）**：PM 全程用 `ask_analyst` 追问三个维度、没用网络工具，
  事件如实显示"（本次未取用任何外部证据）" —— 账本不编造。
  同一次还暴露一处措辞问题：模型把分析师引用写成 `[E-fundamentals]`；提示词已改成
  "[E#] 只给外部证据，分析师按角色名引用"。

### P0 补齐：Market / Memory 两个本地源（2026-11-11）

| 源 id | 形态 | 包装 | 关键语义 |
|---|---|---|---|
| `market:data` | LOCAL / **STRUCTURED** | `DataSpec` + `TopicDataResolver` | 查询用 `code`/`topic`/`freshness`，不是关键词；缓存命中即本地，未命中才走网络（新鲜度由 `Freshness` 表达，不由"web/local"决定） |
| `memory:diagnosis` | LOCAL / **STRUCTURED** | `DiagnosisMemories` | 按**账户 + 股票 + 角色**取记忆，不做关键词扫；`scope.accountId` 为空直接拒 —— 不回落默认账户，否则 S5 修掉的"串味"会以另一种形式回来 |

两者与 `local:docs` 的区别刻意保留：**结构化查询 vs 关键词检索**是不同取用方式，合并成
"一个本地源"会让调用方重新长出分支。`market` 的查询步与 `memory` 的读取步各留了一个
函数式接缝（`TopicQuery` / `MemoryLookup`），测试不联网、不建库。

启动日志现在会打印已注册的证据源（漏 contribute 不会报错、只会少一条路，与能力池同款坑）：
`[evidence] sources=[web:search, web:fetch, local:docs, market:data, memory:diagnosis]`。

测试：`MarketDataSourceTest` 5 例（缺参/未知 topic/映射带出处/空库说原因/取数异常）、
`MemorySourceTest` 5 例（缺参/无账户拒/无记忆/带账户的 uri/读取异常）。1464 全绿、五道守卫全绿。

### NewsSource 与 web:search 的重叠评估（2026-11-11）

结论：**不合并成一个源，但合并成一条路**。

- 二者同为 WEB/KEYWORD，但后端与保证不同：`web:search` 是通用搜索（付费/要凭据，日期不一定有），
  财经新闻是东财/雅虎（免费、恒可用、每条带日期与来源）；
- 合并**实现**的代价太高：`NewsClient` 在 market、`WebSearch` 在 content，塞进一个源要么让
  content 依赖 market，要么把新闻客户端搬进 content（违反"外部世界访问归 market"）；
- 所以合并**入口**：新增 `news:finance` 源，`web_search` 的降级链改为
  `provider → news:finance → 抓 Bing 搜索页`。免费且结构化的排在抓页面之前，模型看到同一个工具、
  同一套 `[E#]`、同一套失败措辞；
- 残留：DAG 经理的 `search_news` 工具与分析师的 `SearchRouter` 仍直连 NewsClient（输出格式被
  提示词/上下文依赖）。它们与 `news:finance` 是**同源不同入口**，不是第二个源 —— 要收需先改提示词，
  留作后续。

测试：`NewsSourceTest` 4 例（映射带日期与来源/asOf 下传/空结果说明/异常），
`WebAbilityTest.webSearchFallsBackToFinanceNewsBeforeBing`。1469 全绿、五道守卫全绿。
P0 现在 6/7，只剩 AnnouncementSource。

### 公告定位：不新增源，作为 POLICY 的别名（2026-11-11）

`AnnouncementsTopicCache` 只是 `TopicCache` 的一个实现，`topics()` 声明 `DataTopic.POLICY`，
读取侧走 `TopicDataResolver` 的普通路径 —— 它**本来就是"本地结构化数据"的一部分**，
只是数据来源是外网公告。给它单开 `announcement:*` 源等于把 POLICY 路径再抄一遍
（同样的缓存、同样的 asOf、同样的失败语义）。

实现：`market:data` 的 `topic` 接受 `ANNOUNCEMENTS` / `ANNOUNCEMENT` / `NOTICE`，
统一映射到 `DataTopic.POLICY`；未知 topic 的报错现在会列出可用值。
测试 `MarketDataSourceTest.announcementsAliasToPolicyTopic` 钉住映射。

P0 至此收口：**7/7（6 个源 + 1 个别名）** —— web:search / web:fetch / local:docs /
market:data / memory:diagnosis / news:finance + announcements 别名。

### PM 拿到 `get_market_data`：结构化取数真跑通（2026-11-11）

- 工具：`get_market_data(topic, code?, freshness?)` —— 走 `market:data` 源（`DataSpec` + `TopicDataResolver`），
  与分析师取数同一条路径，不另开一套；topic 用系统枚举，公告可用 `ANNOUNCEMENTS`（源里映射到 `POLICY`）；
- 编号：与联网工具共用同一个 run 级账本，输出带 `[E#]`；缺必填参数由工具注册表按 schema 拦下；
- 真跑（600015 华夏银行，真模型）：PM 在咨询之后调了 `get_market_data`，证据账本记到
  `[E1] 600015 SIGNALS（eastmoney）（market:data，2026-11-11）` —— 结构化取数从源到账本全链路打通。

**顺带抓到一个数据卫生问题（已处理）**：真跑里出现 `咨询·技术面 桩输出` —— 分析师缓存里混进了
**故障桩的输出**。根因：`AnalystCache` 的键只有 `code + role + date + style`，**没有模型/供应商维度**，
白天用 `tools/llm-stub` 做的注入测试（当时用的是真实 home）把当日缓存写脏了；之后真实模型跑同一只票
直接命中，把桩文本当分析结果用。
处置：全量清掉 `store/diagnosis/analyst-cache/` 里含"桩输出"的 181 个文件（备份 `/tmp/poisoned-cache-backup/`），
清后重跑，四个维度都是真实内容。
**待办**：把模型/供应商（或"stub/production"标记）纳入分析师缓存键 —— 否则换模型、做注入测试、
换供应商都会静默复用旧结果。这次只清数据，没改键。

### 缓存键补上"谁产出的"：模型 + 网关（2026-11-11）

**起因**：真跑里出现 `咨询·技术面 桩输出` —— 故障桩的输出被真实模型当成分析结果复用，全程不报错。

**根因不止"没带模型"**：那次桩运行的**模型名与真实运行相同**（都是默认模型），区别只在
`LLM_BASE_URL`。所以只把模型加入键，那次污染照样会命中 —— 键必须带 **模型 + 网关**。

改动：

| 位置 | 旧键 | 新键 |
|---|---|---|
| 分析师缓存（`AnalystCache`） | `{MARKET}_{code}_{date}_{style}_{role}` | 再加 `_{model}@{provider}` 段（如 `value_mimov26flashhttpsapixiaomimimocomv1`）；条目里也记 `model` |
| 整单结果指纹（`DiagnosisFreshness.logicHash`） | dag + style + rounds + mode | 再拼 `models={fast}:{deep}:{thinking}@{LLM_BASE_URL}`（用配置符号，不让 `core` 认识 `llm` —— 包级环守卫会红） |

`LlmClient` 新增 `modelId()` / `providerId()`（都有默认空实现，测试替身不受影响）。

验证（真跑）：清空缓存后 `mode=light` 601009 —— 七个分析师写出新键名文件
（`..._value_mimov26flashhttpsapixiaomimimocomv1_role_*.json`）；再清掉整单缓存重跑，
七个分析师全部 `reused from cache` —— 写与读都按新键走。1473 测试全绿、五道守卫全绿。

### 模型版本快照：`system_fingerprint` 进缓存键（2026-11-11）

`model@provider` 只能发现**配置**变了；同一个 model id 背后供应商静默换实现时，配置没变、结果变了。
新增 `assess.core.ModelVersion`：把供应商返回的 `system_fingerprint`（优先）或响应回显的 `model`
记成 token（`fp:` / `m:` / `unknown`），按 `model@provider` 持久化到
`store/diagnosis/model-version.json`。

- 分析师缓存键：token 以 `fp:` 开头才拼进键（回显模型与配置模型通常相同，拼进去只是重复）；
- 整单指纹：三档模型各自有 `fp:` 时拼进去；
- **局限写进类注释**：指纹只有调用之后才知道，而键要在调用之前算。所以"进程内发生过一次调用并
  发现变化"之后，旧条目才失联；全程只走缓存时发现不了供应商换实现。这是"不额外付费探测"的代价。

实测（本机供应商）：`system_fingerprint` 不返回，快照记为 `m:mimo-v2.6-flash`，缓存键保持
`model@provider` 不变 —— 功能是"备而不用"，等换到会回指纹的供应商时自动生效。
`AnalystModelKeyTest` 钉住"有指纹时键必须跟着变"。

### 聊天侧三缺口：提示词 / 长期记忆 / 数字接地（2026-11-11）

诊断链路早就有提示词工程、质量门、记忆与反思；聊天链路三样都没有。本轮补的就是这三块，
判据是**"缺了它，agent 只能算一次性问答工具"**。

| 缺什么 | 判据（改之前） | 落点 | 关键约束 |
|---|---|---|---|
| 对话系统提示 | 只有一句"你是 A 股投资分析助手"，模型不知道今天几号、用户是谁 | `harness/prompt/ChatPrompt` | **静态正文必须逐字稳定**（exact-prefix 缓存）；动态内容一律追加在末尾 |
| 跨会话记忆 | 换 sessionId 即白纸，34 个工具里没有任何记忆读写 | `storage.memory.AgentMemoryStore` + `abilities.memory.MemoryAbility` + `MemoryExtractor` | 账户分区；写操作 `WRITE`；抽取要过"信号词门槛 + 字面兜底"两道闸 |
| 数字接地 | 工具挂了也能写出"市盈率 32.5 倍"，且与正确回答长得一模一样 | `harness/guard/NumberGrounding` | 只在本轮**真调过工具**时跑；单百分比不打扰；不重试不改写 |

**两个新端口，都是"内核定义形状、装配层给实现"**：

- `ChatContextSource`（harness → app 的 `ChatBackground`）—— harness 不认识画像/记忆的具体 store，
  与 `AgentModel.withDelta` 是同一条理由（外壳层不许认识领域实现）。
- `TurnMemoryHook`（harness → app）—— 抽取必然要调模型，而 harness 不依赖 assess。

**逐轮提示带来的两处连带修改**（都是必须的）：
1. `AgentModel.withSystemPrompt`：TurnExecution 是容器单例，构造期拿到的日期跑过午夜就是错的；
2. 预算按本轮提示长度重算 —— 提示变长会挤掉对话空间，而窗口仍是硬上限。
   顺带修掉 `withApprovals` 传 `contextPolicy.maxChars()`（已裁剪值）导致**二次裁剪**的旧写法。

**验收**：`mvn verify` 1535 条测试 / 0 失败；五道守卫全绿。真实模型冒烟
（`-Dlive.smoke=true`，默认不跑）实测：提示带上了当天日期与已有记忆，模型按工具纪律
主动说明"本轮没有写记忆的接口"，回合末抽取沉淀 2 条正确记忆。

**落地实测补的缺陷（记忆重复沉淀）**：真对话里同一句"只做中线"被反复记住 ——
`TurnExecution` 交给抽取口的是**带历史**的整段 transcript，于是每轮重抽前几轮的偏好；
且模型已用 `memory_write` 写过之后，回合末兜底还会「换个说法」再写一条
（`1–3 个月` vs `1 到 3 个月`，字面去重挡不住）。修法：只把**本轮**交给沉淀口
（`currentTurnMessages`），抽取 payload 带上**已有记忆**（`digest`，60 条 / 4000 字），
让语义去重由模型做。实测第二轮"再确认一下我的仓位纪律"抽了但新写入 0 条。
测试 1535 → 1541（harness 2 + abilities 4）。

**同日实测又修掉一处误报**：数字接地把 "截至 2026-11-11" 里的日期判成"没有出处"，
给完全正确的行情回答挂了脚注。日期是**口径**（提示词要求写、来自系统提示的今天），
不是工具能给出的数据点 —— `NumberGrounding.isDate` 排除 ISO 日期。
校验的误报比漏报更快毁掉信任：用户一旦习惯性忽略脚注，真的编造数字也会被一起忽略。

**注入策略（同日）**：原规则是"最近 12 条 / 1500 字"，但记忆的写入顺序是
**先交代原则、后补充琐事** —— 按时间截断恰好先丢最重要的。24 条标注语料 + 20 条琐碎事实实测：
"只做中线 / 单票 20% / 不碰 ST / 回撤 15% / 止损纪律"命中 **0/5**（用户与模型都看不见丢了什么）。
改为 `AgentMemoryStore.injectForPrompt`：preference/decision 全进（30 条 / 2000 字），
超限保留最早 4 条（基础约定）+ 最新 26 条（修正），并显式写"另有 N 条未列出"；
fact/note 只取最新 6 条 / 600 字。修复后 **5/5**，注入块 554 字 / 22 行（原 347 字 / 12 行）。
`digest()` 保留给抽取器做去重口径，不再用于注入。测试 1541 → 1544。

**检索打分（同日）**：纯二元组"命中任一二元组即相关"在标注集上 R@5=0.56 / P@5=0.50 ——
"亏多少要走"召回 0 条、"用户说过什么"按新旧返回 5 条（假成功）、"5%"把 15%/500 亿/600519
全带出来。改为 IDF + 相对阈值 0.5 + 数字边界 + 单字兜底（仅二元组全空且查询 ≥4 字，忽略虚词）
+ 措辞别名（匹配视图，不改正文）：R@5=0.88 / P@5=0.75。落成 `MemorySearchQualityTest`
（R≥0.85 / P≥0.70）。写入侧同时要求"名称（代码）"一起写。测试 1544 → 1549。

**实体链接（同日）**：记忆里常只写一个（"持有 600519"），用户问"茅台还在吗"时字面对不上。
`abilities.memory.EntityLinker` 名称↔代码，规则是"全称直接补；短提法只认目录里**唯一**包含它的"——
"茅台"→600519；"银行/集团/时代/平安"多家命中则不补。目录用已加载的 `StockInfoIndex`
（新增 `allCn()` 避免 O(n²)），未加载时退回 TickerResolver 种子且**不触发下载**；
通用词表只兜底种子表（种子里"银行"可能恰好唯一）。测试 1549 → 1559。

**近义记忆合并（同日）**：写入只有字面去重，"1–3 个月"与"1 到 3 个月"会各存一条。
`remember` 补近义判定：数字集合不同/否定标记不一致**绝不合并**（20% vs 10%、碰 vs 不碰）；
一条是另一条展开时保留长的；其余看二元组重叠系数（≥0.6）+ 长度比（≥0.5）。
保留旧 id/createdAt。顺手修掉 `normalizeForCompare` 剥小数点的问题（1.5% ≠ 15%）。
存量用 `consolidate(accountId, dryRun)` 清（dry-run 出报告，apply 才落盘）。
否定标记按词匹配（按单字会把"禁止/回避"里的"止/回"当成否定，实测踩到）。测试 1559 → 1566。

**语义补漏（rerank，同日）**：词法剩下的错是"漏掉"（换个说法查不到），重排解决不了，补漏可以。
`MemoryReranker` 只在词法命中不足时用快档模型挑 1 条关键词没命中的，**只追加**；
候选**只收核心约束**（preference/decision）。混入事实时 R@5 1.00 但 P@5 0.58
（"仓位上限"→"计划降到 60%"），按 kind 收窄后 P 回到 0.73。触发条件实测：
≤4 时 R 1.00/P 0.73；收到 **≤2** 后 R 0.96/P 0.75 —— **严格劣于关闭**（0.96/0.83），
因为唯一有意义的召回收益"止损怎么执行"在词法下有 3 条命中，被 ≤2 关在门外。
≤2 严格劣于关闭（R 0.96/P 0.75 vs 0.96/0.83），已放弃。进一步把候选收到**只补 decision**：
R 0.98 / P 0.76（P 比"核心全补"高 0.03，但没回到关闭的 0.83；「股→高股息」是 preference，丢了）。
再加**约束类查询闸门**（仓位/止损/禁买/偏好…才补，问个股/行情不补）：P 回到 **0.81**，
R 0.98；"茅台/股"不再被补上"跌破就减半"，离关闭（0.96/0.83）只差 0.02 的 P。
最终：**触发 ≤4 + 只在约束类查询 + 只补 decision、默认关** —— 默认 0.96/0.83，
需要"已定规则绝不漏"时打开 0.98/0.81。默认关的理由：错误记忆会被当成"你说过"
（比漏召回难发现）、P 仍低 0.02/R 只 +0.02、多一次快档调用且不确定；合成集 0.81 统计意义有限。
**再测条件**：真实语料（几百条、decision 足够；现在只有 24 条合成/1 条 decision）、
decision 抽取质量提升；门槛 P@5≥0.80 且 R@5>0.96，合成集已达标但真实语料未验证。
测试 1566 → 1578。
0 条不调用，失败退回词法。试过"再验证追加项"：模型把 17 判 no、16 判 yes，不可用。
测试 1566 → 1576。


### 数字修正：新值覆盖旧值（2026-11-12）

近义合并不合并数值不同的条目（20% vs 10% 是两条约束），但"改主意"例外：用户先定 20%、后改 10%，
旧逻辑留下两条，注入时模型可能引用旧值。`AgentMemoryStore.supersedeNumeric`：只对
preference/decision；数字抹成 `#` 后完全相等才算同一句式；数值不同则新值覆盖旧值（沿用 id/createdAt），
历史修正一并清掉。事实不覆盖（持有 600519 vs 000858 是不同标的）。存量用 `consolidate` 第二遍扫描。
真机边界：抽取器把修正写成「上限为 10%（原 20% 已下调）」，旧值与说明进了正文，两条并存。
补 `stripAnnotations`（去括号/句末变更说明，存储只留当前值）+ `canonicalForSupersede`
（不超过/不高于/上限为/上限是 归一），抽取提示词要求只写当前值。
测试 1578 → 1584（数值修正/周期/不同主语/事实/带说明/措辞/存量 dry-run）。


### 动作接地：ID / 工具失败 / 删除记忆（2026-11-12）

真实会话抓到 4 次：无工具调用却声称「已写入 id m-xxx」「写入失败（工具内部错误）」
「清掉两条冲突记忆」。`NumberGrounding` 只管数字，管不到动作声明。
`harness/guard/ActionGrounding`：记忆 ID 必须在本轮工具结果里；工具失败声明必须有失败调用；
删除记忆声明必须有成功的 `memory_forget`。单独的"已记住"不判假（extractor 可能真写），
不重试不改写；自选/定时/报告的动作映射留后续。脚注 + `action_warn`（不算进展信号）。
4 条真实记录写成回归用例 + 正例 + TurnExecution 集成；测试 1584 → 1591。

**第二版（同日）**：动作映射到工具名 —— 自选 `add_to_watchlist`/`remove_from_watchlist`、
定时任务 `schedule_create`/`schedule_cancel`、报告 `save_report`/`write_report`。
关键闸门：同一分句里动作 + 完成态（已/了/成功/完成/好了）才算声称；建议与问句不触发，
否则每句"建议加入自选"都会被判成假声明。真机又抓到一处：模型拒绝编造时**引用**「已加入自选」
会误报 —— 匹配前剥掉引用与模型抄回的 `>（系统校验）` 脚注，含没有/未/不能/虚假的否定分句跳过。
测试 1591 → 1597。

**第三版（同日）**：画像 → `setup_profile`；预警/下单**没有对应工具**，完成态声明直接提示
"当前没有可执行该操作的工具"。下单只认模型自己的完成态（句首「已…」/第一人称/「下单成功」），
"你已买入的…""如果已买入…"不触发。测试 1597 → 1600。

**第四版（同日）**：update 类 —— 更新自选 → add/remove；修改定时任务要求
`schedule_cancel` + `schedule_create` **同时**成功（`requireAll`）；更新报告 → write/save；
更新画像 → setup_profile；更新预警无工具。只读动作（查看/查询）不校验，只读工具也不能当写动作证据。
测试 1600 → 1602。

**第五版（同日）**：update 边界 —— 只读工具不能当写证据；修改定时任务必须取消+创建同时成功；
失败结果不算成功；调整画像归 setup_profile。删除报告/重置画像/撤单没有工具，完成态声明直接提示。
测试 1602 → 1604。


### 工具结果契约 Phase 1：状态与子操作计数（2026-11-12）

调查：真实会话 26 次工具调用，24 ok、2 not-ok —— 两次都是 `add_to_watchlist` 的审批 ASK，
不是错误。`ok/false` 把审批、语义失败、批量部分成功混在一起；部分成功只存在于中文文本。
Phase 1 只改契约与循环：`ToolResult(status,text,succeeded,failed)` + `Tool.invokeResult`
默认包 OK；`AgentLoop` 走 `invokeResult`，`ToolFinished`/`Outcome.toolRuns` 带 status 与计数；
旧 `toolFailures` 保留（ASK 仍算未完成），新判断用 status。批量工具迁移与 guard 切换留 Phase 2/3。
测试 1604 → 1612。


### 工具结果状态矩阵 + Phase 2a（2026-11-12）

`docs/tool-result-status.md` 落定状态语义（OK/ PARTIAL/ FAILED/ NEEDS_APPROVAL/ DENIED）、
逐工具矩阵与迁移顺序。Phase 2a 迁 9 个副作用单操作：memory_write（空白 FAILED、重复 OK 幂等）、
memory_forget（缺 id/未找到 FAILED）、add/remove watchlist（解析为空 FAILED；多 code 部分成功留 2b）、
setup_profile（字段非法/无可写 FAILED）、schedule_create（缺参/cron 失败/创建失败 FAILED）、
schedule_cancel（缺 id/不存在 FAILED）、save_report（IOException FAILED）、run_cancel
（缺参/格式/不存在/取消失败 FAILED）。`write_report` 无失败分支保持默认 OK；批量与只读留 2b/2c。
测试 1612 → 1619。


### Phase 2b：批量工具 PARTIAL + 真实计数（2026-11-12）

`refresh_data` 按 code 统计成功/失败；`holding_review` 统计参与比对的票数/诊断失败数；
`recompute_factors` 统计 ready/skipped 因子；多 code 自选按 CN 6 位代码逐项校验，
无效代码计 failed，混合 `PARTIAL`，移除“未在自选”是 no-op。新增
`ToolResult.counts(text, succeeded, failed)` 统一推导 OK/PARTIAL/FAILED。
`DataRefreshService` 去掉 final 供测试替换，不触发真采集。`deep_diagnosis` 的
“分析覆盖度”仍待定义。测试 1619 → 1623。


### Phase 2c：只读/搜索的源不可用（2026-11-12）

`get_quote` 取不到行情 FAILED；`web_search` 0 结果 OK、provider 失败 FAILED、未配置时新闻源
成功 OK/兜底失败 FAILED；`web_fetch` SSRF/空正文/超时/鉴权/限流/未配置 FAILED；`doc_search`
0 命中 OK、索引失败 FAILED；`read_document` 非法名/格式不支持/IO FAILED；`get_daily_briefing`
缺节 PARTIAL。其余只读默认 OK、异常由循环 FAILED。顺带修掉 doc_search 证据编号变成全角
`[E1】` 的输出回归。测试 1623 → 1625。


### Phase 3：动作接地消费 toolRuns（2026-11-12）

`TurnExecution` 改传 `Outcome.toolRuns`；已迁 18 个工具只看 status：OK 才算成功，
PARTIAL 可支持“部分失败”但不算整体成功，FAILED 是失败，NEEDS_APPROVAL/DENIED 两者都不算。
`memory_write` 幂等、`add_to_watchlist` 重复添加的文本不再误判。未迁工具保留文本兜底；
旧 `check(..., int toolFailures)` 入口当时保留（Phase 2d 已删除）。测试 1625 → 1629。


### ActionGrounding：非动作工具结果声明（2026-11-12）

真机 5 次无工具调用却复述伪结果（未知股票代码/抓取被拒绝/未知记忆 id/没有这个任务/非法股票代码）。
新增“工具返回原文”框架识别 + 股票/抓取/搜索/记忆/定时任务/文档/刷新七类措辞；要求本轮
`ToolRun` 对应工具结果文本有同类证据，拒绝与超时分开。普通解释、条件句、拒绝转述跳过。
测试 1629 → 1634。


### Phase 2d：deep_diagnosis 覆盖度 + ActionGrounding 兜底清理（2026-11-12）

`deep_diagnosis` 状态：覆盖完整 OK；1–6/7 有效 PARTIAL；degraded（6/7 失败）/0 有效/异常/null
FAILED；多 code 全完整 OK、混合 PARTIAL、全败 FAILED；full 提交成功计成功、部分失败 PARTIAL。
`DiagnosisSummary` 打印覆盖度，降级标注“不构成决策建议”。`STRUCTURED_TOOLS` 加入
deep_diagnosis（19 个）；生产路径已迁工具只信 status，未迁工具保留文本兜底；旧 int 入口标兼容。
测试 1634 → 1640。


### ActionGrounding：任务/记忆结果声明变体（2026-11-12）

补“未知的任务 id / 未知任务 id / 没有找到该任务 / 没有找到该记忆 / 记忆不存在”；
schedule_list 空列表“还没有任何定时任务”、memory_search 空结果“没有匹配”也算证据。
测试 1640 → 1641。


### ActionGrounding：web_search / web_fetch 结果声明（2026-11-12）

补正向声明：`来源：外部搜索`、`共/搜到/找到 N 条`、`改用财经新闻源/Bing`、`抓取成功`、
`已抓取到`、`正文可疑`、`抓取通道未就绪`、`外部搜索未配置`；证据分别落到
web_search/doc_search/search_news 和 web_fetch 的结果文本。测试 1641 → 1642。


### Phase 4：memory 保存/检索 + schedule_create 结果声明（2026-11-12）

`memory_write`（保存）补 `已保存/写入长期记忆`（证据：已记住 / id m-… / 已经存在）；
`memory_search` 补匹配 N 条 / 没有匹配 / 没有任何长期记忆；`schedule_create` 补
已创建 id=sch-… / 下次触发 / cron 无法解析 / 没有创建任何任务。测试 1642 → 1643。


### Phase 5：doc_search 与文件读/写结果声明（2026-11-12）

`doc_search` 补本地语料/条数/空结果/未配置；文件读取映射到实际工具 `read_document`
（`已读取文件` 需 `文件：`/`字符数：`/`来源：`，`读取失败` 归入文档失败）；文件写入映射到
`save_report`（`报告已存档`/`文件已写入`，`存档失败` 单独校验）。仓库没有 `write_file`/
`read_file`，未伪造工具名。测试 1643 → 1644。


### Phase 6：todo 与 shell/命令执行声明（2026-11-12）

仓库没有 todo/shell 工具。待办创建/更新/完成走空工具 ActionRule，命令执行成功/失败、
命令输出、退出码、stdout/stderr 走空工具 ResultClaim；声明会提示无工具或无对应结果。
未伪造工具名；建议句与只读待办声明不误报。测试 1644 → 1645。


### Phase 7：剩余工具结果签名（2026-11-12）

补行情/检索、自选/画像、数据覆盖度/更新状态、策略/回测能力/提交/查询、组合风险/持仓体检、
收盘简报/报告生成、诊断耗时/复盘、run 状态、投喂箱等结果签名；无对应工具时告警。
测试 1645 → 1646。


### Phase 8：结果声明清单收口（2026-11-12）

`ActionGrounding.resultClaimLabels()` 盘点 38 类结果声明；新增
`allResultClaimsAreInventoried` 锁标签集合，补搜索结果失败/未配置/空结果、抓取失败、
刷新/重算失败的取证用例。文档新增分组清单。测试 1646 → 1648。


### Phase 9：结果声明边界（2026-11-12）

结果声明/ID 证据只认本轮 `ToolRun.toolCallId`，历史 transcript 不能背书；空结果文本不算
“工具返回原文”。保留审批/拒绝非结果、PARTIAL 非整体成功、问句/条件/否定/引用跳过。
测试 1648 → 1649。


### Phase 10：结果声明参数化覆盖（2026-11-12）

新增 38 个参数的 `@ParameterizedTest`：逐条声明无工具告警、有工具结果不告警（命令类只测告警）。
顺带修出 `无法读取 研报.pdf：…` 的文档声明匹配缺口（文件名在冒号前）。
测试 1649 → 1687。


### PDF 文本读取：PDFBox（2026-11-12）

下载并加入 `org.apache.pdfbox:pdfbox:2.0.37`；新增 `PdfBoxTextExtractor`
（32MB / 200 页 / 30s，独立守护线程，临时文件内存策略，逐页标记，加密拒绝，空文字交给 OCR 降级），
`CapabilityWiring` 从 `UNAVAILABLE` 换绑。`read_document` / `list_inbox` 真正支持文本型 PDF；
扫描件仍显式降级。测试 1687 → 1693。


### Phase 11：扫描件 PDF OCR 降级（2026-11-12）

新增 `PdfOcrExtractor` 接缝（当前 `UNAVAILABLE` 占位，视觉模型未接入）；`DocumentExtractor`
在 PDFBox 无嵌入文字时调用 OCR，区分“未配置 / 识别为空 / OCR 失败”，均不返回空正文。
OCR 成功时把识别质量提示带回 `read_document`。测试 1693 → 1700。


### Phase 12：结果声明英文/印尼语覆盖（2026-11-12）

新增英文/印尼语结果声明变体（复用 38 类标签）与 `Tool returned:`/`Hasil tool:` 框架；
证据仍可按中文工具原文匹配。参数化新增 19 个多语言用例 + 1 个框架用例。
测试 1700 → 1720。


### 账户/云改造 3A：运行态 key 账户化（2026-11-12）

所有"按会话"的运行态 map 从裸 `sessionId` 换成 `SessionKey(accountId, sessionId)`：
`TurnRunner` 的 running/cancelFlags/stallNotified、`AsyncTurns.running`、`TurnQueue.queues/paused`
（删掉 `accountOf` 补丁）、`SteerMailbox.boxes`、`ApprovalGrants.grants`、`SessionStore.live/progress`。
`heartbeat/idleMs/stalled/markDead` 显式带 `accountId`；`SessionRecorder`、`TurnFactory`、
`SessionHandlers` 跟随新签名。旧的单参方法保留为兼容入口，内部走
`RequestContext.require()`，**后台任务必须用显式重载**。

并发回归：`TurnRunnerTest.differentAccountsSameSessionDoNotShareTurnGate` —— A 账户卡住时，
B 账户同 `sessionId` 仍能正常跑完；旧实现会误报 BUSY。测试 1729 → 1730，`mvn verify` 全绿。

**未完成**：Handler 仍大量使用 `accounts.currentId()`（3B）；`WatchlistStore`/`PortfolioService`/
`ScheduleService` 仍隐式取当前账户（3C）；架构守卫与存储端口（3D/4）未开始。


### 账户/云改造 3B：Handler 显式取请求账户（2026-11-12）

新增 `web/support/RequestAccounts`：Handler 只从 `RequestContext` 取 accountId，再按 id
查数据分区元数据；缺失上下文 fail-closed，账户不存在 403，不回退 `local`。
`HttpModule` 注册该入口，16 个 Handler 文件的 **66 处 `accounts.currentId()` + 4 处
`accounts.current()`** 全部迁移；Handler 不再注入按“当前账户”取数的 `AccountStore`
（`MetricsInvalidationHandler` 的全局 `accounts.list()` 除外，它不做当前账户读取）。

三处客户端可传账户的参数收口：`GET /api/ledger/stats?account=`、
`POST /api/maintenance/ledger-backfill?account=`、`GET /api/pm/{style}?account=` 只允许传当前
账户，传别的账户 400；`GET/PUT /api/profile` 的 `userId` 同样只允许当前账户，不能靠
body/query 跨账户写。回测端点的账本回调在线程池执行，账户在 `jobs.submit` 前捕获，
回调内不再读 `RequestContext`。

测试新增 `RequestAccountsTest`（4 个）、会话/PM/Profile 的跨账户拒绝与隔离用例，
测试 1730 → 1737；`mvn verify` 全绿。

**未完成**：`WatchlistStore`/`PortfolioService`/`ScheduleService` 仍隐式取当前账户（3C）；
`ScheduleService.create/cancel` 经 Handler 调用时仍走当前账户；`MetricsInvalidationHandler`
仍跨账户聚合（cloud 管理员权限模型未定）；架构守卫（3D）未开始。


### 账户/云改造 3C：存储与服务显式账户（2026-11-12）

`WatchlistStore`/`PortfolioService`/`ScheduleService` 不再持有 `AccountStore`、不再读
“当前账户”：

- `WatchlistStore`：`load/update/save(accountId, market, ...)`；构造只收 `homeDir`；旧布局仍一次性迁入 `local`。
- `PortfolioService`：`state(accountId)` / `execute(accountId, ...)`；内部按显式账户 `bind`，
  不同账户自动重载，写路径永远是“算这笔交易时传入的那个账户”。
- `ScheduleService`：`create/list/cancel(accountId, ...)`；`AutomationAbility.Schedules` 接口同步带账户，
  `toolsFor(ctx)` 捕获 `ctx.accountId()`。
- `ScheduleRunner.fire(AccountContext, schedule)` 不再读 `accounts.current()`；`ScheduleLoop` 传入账户对象。
- 自选数据采集：`DataCollector.collectWatchlist(accountId)` / `watchlist(accountId)`；启动预热遍历
  `AccountStore.list()` 逐账户采集，不再只采当前账户。
- Handler 侧（`MarketHandlers`/`MarketQuoteHandlers`/`MarketDataHandlers`/`AnalysisBacktestHandlers` 等）
  全部经 `RequestAccounts.id()` 传账户。

测试新增自选两账户显式隔离/非法 id、自动化工具账户透传；`PortfolioServiceTest` 多账户用例改为显式账户。
测试 1737 → 1740；`mvn verify` 全绿。

**未完成**：`ScheduleLoop` 仍用 `accounts.list()` 扫描全部账户（这是全局调度，应保留）；
`MetricsInvalidationHandler` 仍跨账户聚合；架构守卫（3D）与存储端口（4）未开始。


### 账户/云改造 3D：清理兼容重载与架构守卫（2026-11-12）

删除 3A 留下的“账户从当前请求上下文现取”的兼容重载：

- `TurnRunner.cancel/isCancelled/isRunning(String)`；
- `AsyncTurns.interrupt/isRunning(String)`；
- `TurnFactory.interrupt/isQueuePaused/queuedCount/steeringCount(String)`；
- `ApprovalGrants.grant/revoke/isGranted/granted/clear(String, ...)`。

现在所有运行态入口都要求显式 `accountId` + `sessionId`（或 `SessionKey`）。编译器已经守住了
调用点；另外补了两层守卫：

- `AccountKeyGuardTest`（harness）：反射断言不存在裸 sessionId 重载；
- `AccountBoundaryGuardTest`（app）：源码扫描 Handler 不得出现 `accounts.current()/currentId()`，
  Watchlist/Portfolio/Schedule 不得依赖 `AccountStore`；
- `scripts/check-retired.sh` 加同样的源码 grep，`mvn verify` 阶段先跑。

测试 1740 → 1744；`mvn verify` 全绿（`check-retired` 通过）。

**未完成**：存储端口（4）与 cloud 适配器/入口（5）；`MetricsInvalidationHandler` 的跨账户聚合
仍待 cloud 管理员权限模型。


### 账户/云改造 4：账户私有状态端口（2026-11-12）

先把**云适配器需要替换的账户私有状态**抽成端口，本地实现保持原样并通过绑定注入：

| 端口 | 本地实现 | 绑定位置 |
|---|---|---|
| `WatchlistPort`（account） | `WatchlistStore` | `StorageWiring` |
| `PortfolioPort`（abilities） | `PortfolioService` | `QuantWiring` |
| `SessionStorePort`（session） | `SessionStore`（JSONL 事件流） | `SessionModule` |
| `AgentMemoryPort`（storage.memory） | `AgentMemoryStore`（JSON） | `CapabilityWiring` |
| `AutomationAbility.Schedules`（已有） | `ScheduleService` | `CapabilityWiring` |

消费者（Handler / MarketAbility / DailyBriefing / PortfolioAbility / MemoryAbility /
ChatBackground / SessionRecorder / SessionHub / TurnRunner / TurnFactory）改为依赖端口；
本地实现同时保留具体类绑定，测试与本地装配仍可直接 `new` 具体类。

端口值类型暂时复用本地 record（事件信封、三态、PortfolioState/Trade、Memory Entry），
这样换存储实现不改变协议形状；**端口方法一律显式 accountId，没有当前账户重载**。
`StoragePortGuardTest` 钉住“本地实现必须实现端口”。

测试 1744 → 1745；`mvn verify` 全绿。

**未完成**：`DiagnosisStore`/`ScheduleStore`/`AccountStore`/`UserProfileStore` 仍是具体类
（调度工具的 `AutomationAbility.Schedules` 已是端口，但运行记录存储未端口化）；
cloud 适配器与入口（5）下一步。


### 账户/云改造 5：cloud 入口与内部认证（2026-11-12）

新增第 15 个模块 `jujin-agent-cloud`：

- `CloudApp.main()`：cloud profile 入口，复用 `DataModule`/`SessionModule`/`AnalysisModule`/
  `HttpModule` 的业务装配，但用 `CloudModule` 替代 local `AppModule`；
- `CloudModule`：注册 `CloudAuthFilter`、`CloudAccountDirectory`，并提供
  `/internal/v1/chat`、`/internal/v1/sessions/*`、`/internal/v1/diagnose/*` 别名；
- `CloudAuthFilter`：只认 `Authorization: Bearer <内部 JWT>`；HS256 校验，强校验
  `aud=jujin-agent`、`exp`、可选 `iss`、`account_id`/`sub`，失败 401，
  **不回落到 local**；
- `CloudJwtVerifier`：JDK HMAC-SHA256 最小实现（无第三方 JWT 依赖），拒绝 `alg=none`
  与错签名；请求 id 可由 `X-Request-Id` 覆盖；
- `CloudAccountDirectory`：实现 `AccountDirectoryPort`，只返回当前已验证 JWT 的账户，
  跨 accountId 查询为空（`RequestAccounts` 会 403）。

`AppModule` 拆成 `SharedAppModule`（通用装配）+ local 外壳；cloud 不使用
`LocalAccountContextFilter`，因此本地默认账户不会成为云端回退路径。

测试：JWT 有效/过期/错 aud/错签名/缺字段，filter 401 与上下文绑定，
账户目录跨租户拒绝，cloud 入口真实启动后内部路由无 token 401 / 有 token 200。
本地存储端口仍绑定 local 实现；Postgres/对象存储适配器待下一步替换端口绑定。

`mvn verify` 全绿；测试 1745 → 1756。


### 账户/云改造 6：cloud Postgres 端口实现（2026-11-12）

`jujin-agent-cloud` 增加 Postgres 存储层：

- `CloudDatabase`：连接池配置（`agent.cloud.postgres.url/username/password` +
  `pool.max-size/min-idle/connection-timeout`），启动时执行 `db/schema/cloud/` 迁移
  （独立账本 `_migrations_cloud`）；URL 缺失直接失败，不回落本地；
- `db/schema/cloud/V1__init.sql`：`cloud_watchlist`、`cloud_portfolio`、`cloud_memory`、
  `cloud_session`，共享 schema、每表带 `account_id`；
- 四个端口替换为 Postgres 实现并 `.primary()`：
  - `PostgresWatchlistStore` → `WatchlistPort`
  - `PostgresPortfolioRepository` + `PortfolioService` → `PortfolioPort`
  - `PostgresMemoryRepository` + `AgentMemoryStore` → `AgentMemoryPort`
  - `PostgresSessionStore` → `SessionStorePort`
- 本地实现保留：`DataModule`/`SessionModule` 仍绑定本地具体类；cloud 的端口主绑定覆盖注入，
  业务逻辑（组合计算、记忆检索、seq/三态）不复制。

测试用 H2 PostgreSQL 模式跑端口契约（连接池/迁移/账户隔离/组合/记忆/会话队列），不依赖外部 PG；
真实部署需在 cloud 运行时提供 PostgreSQL JDBC 驱动。测试 1756 → 1760，`mvn verify` 全绿。

**未完成/边界**：`DiagnosisStore`、`ScheduleStore`、`AccountStore`、`UserProfileStore` 仍本地；
`cloud_session` 当前是单行 JSONL，多副本并发写需要行锁/事件表分片；`CloudApp` 的行情/调度
仍复用本地实现，真实生产需按端口继续替换。


### 账户/云改造 7：诊断/调度/账户/画像端口化（2026-11-12）

补齐剩余四组账户私有数据端口，并在 cloud 用 Postgres 主绑定替换：

| 端口 | 本地实现 | cloud 实现 |
|---|---|---|
| `AccountDirectoryPort` | `AccountStore` | `PostgresAccountDirectory`（`cloud_account`） |
| `UserProfilePort` | `UserProfileStore` | `PostgresUserProfileStore`（`cloud_user_profile`） |
| `ScheduleStorePort` | `ScheduleStore` | `PostgresScheduleStore`（`cloud_schedule` / `cloud_schedule_run`） |
| `DiagnosisStorePort` | `DiagnosisStore` | `PostgresDiagnosisStore`（`cloud_diagnosis`） |

配套：

- `UserProfileStore` 暴露 `parseProfile` 给 cloud 复用字段解析；`ProfileFacts`/`ChatBackground`/
  `AgentWiring`/`ProfileHandlers` 改依赖 `UserProfilePort`；
- `DiagnosisStore` 实现 `DiagnosisStorePort`，序列化/解析规则改为可复用静态方法；诊断 handlers
  改依赖端口；cloud 实现复用同一套账本/角色观点写入规则；
- `ScheduleStore` 实现 `ScheduleStorePort`，`ScheduleService`/`ScheduleLoop`/`ScheduleRunner`/
  `SystemHandlers` 改依赖端口；
- `CloudModule` 对 four ports 使用 `.primary()` 覆盖，本地 profile 绑定不变；
- `db/schema/cloud/V1__init.sql` 增加四张表。

测试用 H2 PostgreSQL 模式覆盖画像/账户目录/调度/诊断端口；测试 1760 → 1763，`mvn verify` 全绿。

**未完成/边界**：`DiagnosisStore` 的本地实现仍写文件；`ScheduleLoop` 仍从本地 `AccountStore`
枚举账户（cloud 多租户调度应由 BFF/共享账户目录驱动）；账本/归因仍是本地 SQLite；
`cloud_session` 仍是单行 JSONL，多副本并发写需要行锁/事件表分片。


### 账户/云改造 8：归因账本端口化 + 调度共享账户目录（2026-11-12）

- 新增 `AccountDatabasePort`（storage.db）：只回答“这个 accountId 用哪个 Database”。
  本地 `AccountDatabases` 按账户开 SQLite；cloud `PostgresAccountDatabases` 返回共享
  Postgres Database，表由 `db/schema/cloud-account/` 迁移。
- `AttributionStore` 改为依赖 `AccountDatabasePort`，SQL/回填/统计逻辑不变；
  cloud 通过 Postgres 账户库适配器运行同一份逻辑。补 `AttributionStorePort` 完整端口
  （写 + 回填 + 统计），本地/cloud 都绑定。
- `AttributionStore.insertDecision` 去掉 SQLite 专用 `INSERT OR REPLACE`，改用
  `Dialect.upsertClause`（本地 SQLite / cloud Postgres 同一路径）。
- `ScheduleLoop` 改为依赖 `AccountDirectoryPort`；本地绑定 `AccountStore`，
  cloud 绑定 `PostgresAccountDirectory`。无请求上下文的调度扫描走共享目录，
  请求内仍只返回当前租户。

测试 1763（与上一步相同，新增适配器覆盖；本地/cloud 入口全绿）。`mvn verify` 全绿。

**注意**：H2 的 PostgreSQL 方言不支持 `ON CONFLICT`，归因 upsert 的 Postgres 契约未在 H2 中覆盖；
需要真实 PostgreSQL 做一次集成测试。`ScheduleLoop` 的云调度仍依赖 cloud_account 已被 JWT 请求
或 BFF 同步写入；多副本认领/租约仍未实现。


### 账户/云改造 9：真实 Postgres 集成测试与调度租约（2026-11-12）

- 新增 `PostgresIntegrationTest`（`@EnabledIfEnvironmentVariable JJ_TEST_POSTGRES_URL`）：
  - 真实 Postgres 下验证 `decision_ledger` 的 `ON CONFLICT` upsert 幂等/覆盖；
  - 验证 `cloud_schedule` 租约 CAS、过期回收、他副本认领。
  - 本机没有 PostgreSQL/驱动，`mvn verify` 中该测试跳过（不是伪造通过）；CI/发布前必须带 DSN 跑一次。
- `ScheduleStorePort` 增加 `claimDue(owner, ttl)` / `renewLease` / `reclaimExpiredLeases`：
  - 本地 SQLite（`V602__schedule_lease.sql`）与 cloud Postgres（`V2__schedule_lease.sql`）都记录
    `lease_owner` / `lease_expires_at`；
  - `claimDue` 同时 CAS `next_fire_at` 与 active lease，避免第二副本抢走；
  - `ScheduleLoop` 用实例 id（host:pid）+ 5 分钟租约认领；`ScheduleRunner` 心跳续租；
  - 过期租约按 cron 重排后允许其他副本再次认领；`rescheduleOrphans` 不再抢 active lease。
- 新增 `ScheduleLeaseTest` 覆盖本地 CAS/续租/过期回收/孤儿重排。

测试 1763 → 1768（+3 租约，+2 真实 PG 默认跳过）；`mvn verify` 全绿。

**边界**：真实 PG 集成测试默认未执行（本机无 PG/驱动）；`cloud_account` 仍由 JWT/BFF 登记；
租约 TTL 是固定 5 分钟，超长任务依赖心跳续租；多副本事件流/会话写仍未做行锁。


### 账户/云改造 10：cloud_session 逐事件表 + 行锁 seq（2026-11-12）

旧实现把整个会话事件流放在 `cloud_session.events` 一行 JSONL 中：两个副本同时 append 会
互相覆盖，且单行更新是写热点。现在：

- `db/schema/cloud/V3__session_events.sql` 新增 `cloud_session_event`，主键
  `(account_id, session_id, seq)`；事件逐行写入，不再整行覆盖；
- `PostgresSessionStore.nextSeq` 在数据库事务里 `SELECT seq ... FOR UPDATE` 锁会话行，
  跨副本串行分配；`append` 先查同 seq 幂等再插入；
- 启动时把旧 `cloud_session.events` JSONL 拆进事件表并清空旧列（升级兼容）；
- `sessions/messages/exists` 改为从事件表读取/计数；`cloud_session` 只保留元数据、
  队列、心跳和 seq 分配器。

H2 模式新增双 store 实例顺序分配测试；`PostgresIntegrationTest` 增加并发 append
（20 个任务、两个 store 实例）验证 seq 不重复、事件不丢。测试 1768 → 1769，
`mvn verify` 全绿；真实 PG 用例仍因本机无 PG 跳过（现在共 3 个）。

**边界**：事件表没有按时间分区/归档；`FOR UPDATE` 是会话行锁，单会话极高并发时
seq 分配会串行（正确性优先）；旧 JSONL 迁移失败只告警，需运维检查。


### 账户/云改造 11：cloud_session_event 月分区与归档（2026-11-12）

事件表从单表改为**应用层月分区**（普通表，H2/Postgres 通用）：

- `db/schema/cloud/V4__session_event_partitions.sql` 新增 `cloud_session_event_partition`
  注册表与 `cloud_session_event_archive` 归档表；
- 事件写入按 `at` 的 UTC 月份落到 `cloud_session_event_YYYYMM`，首次写入自动建分区；
- 读取合并 V3 基表（升级迁移后为空）+ 所有月分区，按 seq 排序；
- 启动时把 V3 `cloud_session_event` 基表事件迁入月分区并清空基表；
- `PostgresSessionStore.archiveOldPartitions(retentionMonths)`：
  把早于“当前月 - 保留月数”的完整月分区复制到归档表（按主键去重）、删除分区和注册项；
- `CloudSessionArchiver` RuntimeHook 启动时按 `agent.cloud.session.retention-months`（默认 12）归档。

新增 H2 归档测试与真实 PG 归档测试（env-gated）。测试 1769 → 1771，
`mvn verify` 全绿；真实 PG 用例本机仍跳过（4 个）。

**边界**：这是应用层月分区，不是 PostgreSQL 声明式 `PARTITION BY`；读取会逐个分区查询
（未做 UNION 下推/分区裁剪），分区数量增长后需要优化；归档只在启动时跑，且当前月永不归档；
多副本同时归档时删除分区会有一个失败，属于幂等可接受竞态。


### 账户/云改造 12：归档定时任务与分区裁剪（2026-11-12）

- `CloudSessionArchiver` 从“仅启动一次”改为每日定时：
  - 启动先跑一次；
  - 之后每 `agent.cloud.session.archive-interval-minutes`（默认 1440）执行；
  - `stop` 关闭归档线程。
- 分区裁剪：新增 `cloud_session_event_month(account_id, session_id, partition_month)`：
  - append/迁移时登记会话实际出现的月份；
  - `events/countEvents` 只扫描该会话的月分区 + V3 基表，不再全表枚举；
  - 归档时同步删除这些映射。
- `db/schema/cloud/V5__session_event_month_index.sql`。

测试 1771 保持全绿（新增行为由现有 `CloudStorageAdaptersTest`/PG 测试覆盖）；
`mvn verify` BUILD SUCCESS。

**边界**：每日定时从进程启动时刻起算，不做跨副本选主（多副本会各自归档，删除操作幂等）；
分区裁剪是应用层 SQL 列表，不是数据库原生 partition pruning；归档当前月永不处理。


### 账户/云改造 13：归档选主（2026-11-12）

- `db/schema/cloud/V6__archive_lease.sql` 新增 `cloud_archive_lease`；
- `PostgresSessionStore.acquireArchiveLease(owner, ttl)` / `releaseArchiveLease(owner)`：
  事务内检查租约，active 且 owner 不同则失败；过期可抢占；
- `CloudSessionArchiver` 每个副本都起每日定时器，但只有拿到租约的副本执行归档；
  启动先试一次，之后按 `archive-interval-minutes`（默认 1440）重试；
- 租约 TTL 30 分钟；归档结束释放；异常也释放，下一轮重新选主；
- H2 双 owner 互斥/释放/过期抢占测试；真实 PG 集成测试增加同一用例。

测试 1771 → 1773（+1 H2 选主，+1 PG 默认跳过）；`mvn verify` 全绿。

**边界**：租约固定 30 分钟不续租，归档若超过 30 分钟可能被另一副本接管（当前归档预期远小于此）；
选主只约束归档，不影响会话写入/调度租约；多副本仍需共享 Postgres。


### 账户/云改造 14：归档租约续租 + 真实 PostgreSQL 验证（2026-11-12）

- `PostgresSessionStore.renewArchiveLease(owner, ttl)`：只有当前 owner 且租约未过期才续；
- `CloudSessionArchiver` 在 leader 归档期间用**独立续租线程**每 TTL/3 续租，
  避免归档超过 30 分钟被其他副本抢占；归档结束/异常停止续租并释放；
- 引入 `org.postgresql:postgresql:42.7.7`（runtime）；
- 本机 PostgreSQL 18.6／`jujin8` 上真实跑 `PostgresIntegrationTest`：**5/5 通过**，覆盖
  `ON CONFLICT` 归因 upsert、会话并发 seq、月分区归档、调度租约、归档选主。

**实跑发现并修复的并发缺陷**：Freeway `Database` 在任意线程持有事务时会拒绝其他线程借连接；
cloud adapter 原先的 `db.transaction(...)` 会让并发请求互相打断。已将 cloud 侧写入改为
单语句原子 upsert / `UPDATE ... RETURNING` / H2 分支同步，不再在共享 Database 上开事务。

**安全边界**：本机 PG 仍是 localhost + trust，仅用于本机集成测试；未修改 `listen_addresses`
或 `pg_hba.conf`。云部署前必须建专用角色/密码并切 scram-sha-256，再按部署网络调整监听。

默认 `mvn verify` 仍跳过环境门控的 5 个 PG 用例；带
`JJ_TEST_POSTGRES_URL=jdbc:postgresql://127.0.0.1:5432/jujin8` 实跑 5/5 通过。
测试总数 1773（默认 10 skip）。


### 账户/云改造 15：运行时租约与审批跨副本（2026-11-12）

- 新增 `TurnLeaseStore`：
  - 本地 `InMemoryTurnLeaseStore`；
  - cloud `PostgresTurnLeaseStore`（`cloud_turn_lease`）：会话闸 generation、取消标记、
    卡住通知标记都落共享库；租约 60s，`TurnRunner` 心跳续租；
- `TurnRunner` 移除进程内 `running/cancelFlags/stallNotified` map，改为依赖 `TurnLeaseStore`；
  cloud 使用 `.primary()` Postgres 实现；
- 新增 `ApprovalGrantStore`：
  - 本地 `InMemoryApprovalGrantStore`；
  - cloud `PostgresApprovalGrantStore`（`cloud_approval_grant`）；
  - `ApprovalGrants` 委托存储，本地/cloud wiring 分别绑定；
- cloud schema 增加 `cloud_turn_lease`、`cloud_approval_grant`；
- `PostgresIntegrationTest` 增加运行时租约/审批用例，本机 PG 6/6 通过。

测试 1773 → 1775（H2 +1，PG +1 默认跳过）；`mvn verify` 全绿。

**边界**：`TurnQueue` 与 `SteerMailbox` 仍是 harness 进程内状态（队列有 SessionStore 快照，
但没有跨副本轮询）；多副本请求仍需会话粘性，或下一步把它们也端口化。取消/审批已跨副本，
但 `AsyncTurns.running` 仍主要用于本实例并发计数。


### 账户/云改造 16：TurnQueue / SteerMailbox 跨副本（2026-11-12）

- `TurnQueue` 抽出 `TurnQueueBackend`：
  - 本地 `InMemoryTurnQueueBackend`（保留 Sink 落盘语义）；
  - cloud `PostgresTurnQueueBackend`：每项一行 `cloud_turn_queue`，位置由
    `cloud_turn_queue_state.next_pos/front_pos` 分配，支持 pause/resume/restore/poll；
- `SteerMailbox` 抽出 `SteerMailboxBackend`：
  - 本地 `InMemorySteerMailboxBackend`；
  - cloud `PostgresSteerMailboxBackend`：`cloud_steer_note` + `cloud_steer_state`；
- `TurnFactory` 改为注入 `SteerMailbox`（本地/cloud wiring 分别绑定），`TurnQueue` 仍注入；
- cloud schema 增加 `cloud_turn_queue*` / `cloud_steer*`。

真实 PG 集成测试新增跨副本队列/插话用例，本机 **7/7 通过**（含此前的会话/租约/归档）。
默认 `mvn verify` 测试 1775 → 1777（+1 H2，+1 PG 默认跳过）。

**边界**：队列的“上限 8 条”是读后写检查，极端跨副本并发下可能短暂超过上限；
`AsyncTurns.running` 仍是本实例并发计数；队列/插话已可在任意副本读取，但聊天请求仍应
按会话路由（同会话的事件流/执行位置需要额外亲和性）。


### 账户/云改造 17：AsyncTurns 运行登记与队列上限跨副本（2026-11-12）

- `AsyncTurns` 的 `running` 改为 `AsyncRunningStore`：
  - 本地 `InMemoryAsyncRunningStore`；
  - cloud `PostgresAsyncRunningStore`（`cloud_async_running`，10 分钟 TTL）；
  - `submit` 的重复拒绝、`isRunning`、`runningCount` 都走共享登记；
- `cloud_turn_queue_state` 增加 `queued`，offer/offerFront 用单条 CAS 原子检查上限，
  poll/restore 同步维护，队列上限 8 不再存在“读后写”跨副本竞态；
- `db/schema/cloud/V10__async_running.sql` / `V11__queue_limit.sql`。

真实 PG 集成测试新增异步运行/队列上限用例，本机 **8/8 通过**。
默认 `mvn verify` 测试 1777 → 1779（+1 H2，+1 PG 默认跳过）。

**边界**：`AsyncRunningStore` 10 分钟 TTL 没有心跳续期；超过 10 分钟的异步任务可能被
第二副本再次受理（TurnRunner 的 60s 租约仍会阻止同时执行）。队列上限已原子化，但
`offerFront` 在极端并发下仍可能返回“已放入但随后被另一副本先 poll”。


### 账户/云改造 18：异步运行登记续期（2026-11-12）

- `AsyncRunningStore` 增加 `touch(key)`；`PostgresAsyncRunningStore` 只在登记仍存在且未过期时续期。
- `AsyncTurns` 为每个已受理任务启动独立续期线程（每 3 分钟），任务结束/拒绝时取消；
  避免超过 10 分钟的长任务被另一副本误判为“已释放”而重复受理。
- cloud/DB 测试不再使用 H2：`CloudStorageAdaptersTest`、`CloudEntryWiringTest`、
  `PostgresIntegrationTest` 默认直连本机 `jujin8`（可用 `JJ_TEST_POSTGRES_*` 覆盖）。
- 测试 1775（默认 4 skip，均为非 cloud 的既有跳过）；真实 PG 8/8 通过。

**边界**：续期线程随异步任务生命周期，不跨进程迁移；进程崩溃后登记最多 10 分钟过期。


### 账户/云改造 19：PostgreSQL 连接配置收口（2026-11-12）

- `CloudPostgresConfig` 统一声明连接键：
  `agent.cloud.postgres.url/username/password` 与池参数；
  `CloudDatabase`/`CloudApp` 只引用常量；
- cloud 测试不再在三个测试类里硬编码地址/账号/密码：
  - `jujin-agent-cloud/src/test/resources/postgres-test.properties` 是唯一测试默认配置；
  - `PostgresTestSupport` 按 `JJ_TEST_POSTGRES_*` → `JJ_CLOUD_POSTGRES_*` → 系统属性 →
    测试文件 的顺序解析；
- 生产入口继续使用 `JJ_CLOUD_POSTGRES_*`；测试可用 `JJ_TEST_POSTGRES_*` 覆盖。

默认 `mvn verify` 1775 测试通过，cloud/DB 用例直接使用 PG。


### 账户/云改造 20：全局异步并发槽（2026-11-13）

- 新增 `AsyncSlotStore`：
  - 本地 `InMemoryAsyncSlotStore`；
  - cloud `PostgresAsyncSlotStore`（`cloud_async_slot`，2 个槽，TTL 续期）；
- `AsyncTurns` 提交时先占全局槽，任务结束/拒绝释放；心跳同时续会话运行登记与槽；
- 本地 profile 仍用进程内槽；cloud 用 `.primary()` Postgres 实现；
- `db/schema/cloud/V12__async_slots.sql` 初始化 2 个槽位。

测试新增跨实例槽互斥/释放/续期；默认 `mvn verify` 1776 测试、4 skip，真实 PG 用例全部执行。


### 账户/云改造 21：剩余的全局账户枚举收口（2026-11-13）

- `ScheduledTasks` 的账本回填、`DataRuntimeWiring` 的自选预热从
  `AccountStore.list()` 改为 `AccountDirectoryPort.list()`：
  - 本地仍是 `AccountStore`；
  - cloud 走 `PostgresAccountDirectory` 的共享 `cloud_account`；
- `MetricsInvalidationHandler` 不再用 `AccountStore.list()` 跨账户聚合，改为只统计
  `RequestAccounts.id()` 当前请求账户；跨账户统计留给未来的管理员接口。

默认 `mvn verify` 1776 测试全绿（4 skip）。

**边界**：`MetricsInvalidationHandler` 的跨账户汇总能力被移除；如需运维总览，应另建
带管理员权限的接口，而不是让普通 Handler 枚举所有账户。


### 账户/云改造 22：心法库走共享账户库（2026-11-13）

- `PlaybookStore` 从 `AccountDatabases` 改为 `AccountDatabasePort`：
  - 本地 profile 仍是 SQLite `account.db`；
  - cloud 走 `PostgresAccountDatabases`，与归因账本共用共享 Postgres；
- `db/schema/cloud-account/V2__playbook.sql` 增加 `playbook_entry` 表与索引；
- 测试新增 Playbook 在 Postgres 账户库的创建/列表/账户隔离。

默认 `mvn verify` 1776 → 1777 测试（4 skip），cloud/DB 用例全部真实 PG。

**已完成**：上述三项已端口化（见 23）；`AnalystCache` 也补上账户隔离。

### 账户/云改造 23：剩余账户私有状态端口化（2026-11-13）

- 新增 `DiagnosisMemoryStore`：本地 `FileDiagnosisMemoryStore` 保留
  `accounts/<id>/diagnosis/memory/` 与旧数据迁移；cloud `PostgresDiagnosisMemoryStore`
  写共享 `cloud_diagnosis_memory` / `cloud_diagnosis_reflection`；TTL、轮转、反思逻辑
  仍只有 `DiagnosisMemory` 一份。
- 新增 `AlertStorePort`：本地 `FileAlertStore` 保留 `accounts/<id>/alerts.json`；
  cloud `PostgresAlertStore` 写 `cloud_alert`。
- 新增 `NodeDetailStore`：API 强制 `accountId`；本地落
  `accounts/<id>/diagnosis/node-cache/`，旧全局 node-cache 迁入 `local`；cloud 写
  `cloud_node_detail`。
- `AnalystCache` 也补上账户维度（`accounts/<id>/diagnosis/analyst-cache/`）——
  分析师 prompt 含账户记忆/心法，全局缓存会跨账户复用。
- 节点明细/分析师缓存纳入 `MemoryCatalog` 的 ACCOUNT scope；`RetentionSweep` 逐账户清理。
- cloud schema 新增 `V13__node_detail.sql`、`V14__alerts.sql`、`V15__diagnosis_memory.sql`。
- 测试 1777 → 1782（4 skip），真实 PostgreSQL 用例全绿。

### 账户化：ReportStore（2026-11-13）

- `ReportStore.draft/find/draftCount/save/savedReports` 全部显式接收 `accountId`；
  草稿按账户独立 LRU，存档落在 `accounts/<id>/reports/`；
- `ReportAbility` 从 `AbilityContext` 取账户，不再有隐式全局报告命名空间；
- `MemoryCatalog` 登记 `reports` 为 ACCOUNT scope，`RetentionSweep` 逐账户清理；
- 测试 1782 → 1783。

**后续**：`DocumentStore`/`DocSearchStore` 已按账户分区（见下一条）；仓库没有名为
`ExtractionJob` 的类。

### 账户化：文档抽取链路（2026-11-13）

- `DocumentStore` 的物化、正文读取、索引列举/查找全部显式接收 `accountId`，
  落在 `accounts/<id>/documents/`；旧全局 `outputs/extract` 首次启动归入 `local`。
- `DocSearchStore.search` 与 `LocalCorpusSource` 强制账户；`WebAbility` 从
  `AbilityContext`/调用方取账户，`doc_search`/`web_fetch` 不再跨账户物化或检索。
- `DocumentAbility` 的投喂物化、`ReportStore` 的引用校验与 `index=true` 存档都带账户。
- `MemoryCatalog` 新增 `documents` ACCOUNT scope。
- 测试 1783 → 1787（新增账户隔离/旧数据迁移用例）。

### 账户化：InboxStore + 云对象存储端口（2026-11-13）

- 新增 `ObjectStoragePort`（bucket/key），本地 `FileObjectStorage` 映射到既有
  `accounts/<id>/inbox/`，cloud `PostgresObjectStorage` 落共享 `cloud_object`；
- `InboxStore` 改为 `put/list/read` 字节接口，不再返回/接收本地 `Path`；
  `DocumentAbility.read_document` 同步改为读取对象字节；
- `MemoryCatalog` 新增 `inbox` ACCOUNT scope；
- 测试 1787 → 1788（新增 Inbox 云端二进制/账户隔离用例）。

### 正文迁对象存储：DocumentStore / ReportStore（2026-11-13）

- `DocumentStore` 的正文/索引走 `ObjectStoragePort`（bucket `accounts`，
  key `<id>/documents/`）；`DocSearchStore` 从对象存储读正文；
- `ReportStore` 的 Markdown/HTML 走对象存储，`Saved.mdKey/htmlKey` 取代本地 `Path`，
  `savedReports` 返回对象键；
- 旧全局/账户目录文件由两个 store 首次启动迁入对象存储；
- 测试 1788 → 1789（新增云端文档/报告正文对象存储用例）。

**索引收口（同日）**：`document_index` 落账户库（本地 SQLite V603 / cloud
`cloud-account/V3`），`DocumentStore` 用单条 upsert；对象 JSONL 只作为旧数据迁移源。
正文仍在 `ObjectStoragePort`，不再有对象索引读-改-写丢更新的问题。

### 报告索引落账户库（2026-11-13）

- 新增 `report_index`（本地 V604 / cloud `cloud-account/V4`）；
- `ReportStore.save` 单条 upsert，`savedReports` 从账户库查询；正文仍走对象存储；
- 旧对象目录中的报告首次访问补登记；
- 测试 1789 → 1790。

### 清理旧索引对象（2026-11-13）

- `DocumentStore` 启动扫描 `<id>/documents/index.jsonl` 对象；
- 旧行 `ON CONFLICT DO NOTHING` 补入 `document_index`（不覆盖新数据），随后删除旧对象；
- 库已有索引时也执行清理，避免旧对象成为第二真值；
- 测试 1790 → 1791。

### 账户库索引一致性校验（2026-11-13）

- `DocumentStore.audit(accountId)`：索引正文存在、sha256/字符数一致、孤儿正文、
  残留旧索引对象；
- `ReportStore.audit(accountId)`：md/html 对象存在、孤儿报告正文；
- `IndexAudit` 只报告、不自动删除/补写；写路径改为“正文失败不写索引、索引失败报错”；
- 测试 1791 → 1793。

**接入定时任务（同日）**：`content-audit` 每日 04:00（`agent.scheduler.content-audit`
可覆盖）遍历账户目录，调用 `ContentIndexAuditor`；有问题时 WARN + `ContentIndexAlert`
SSE + Webhook，无问题只记 INFO。审计仍只报告、不自动修复。

- 测试 1793 → 1794（新增 auditor 汇总测试）。

**边界**：按账户按需审计；定时任务默认每日一次，不在启动时全量扫描。

### 索引修复能力（2026-11-13）

- 新增 `IndexRepair`：默认 dry-run，显式 `apply=true` 才落变更；
- 安全修复：删遗留对象索引、孤儿报告补登记；`pruneDangling=true` 才删除悬空索引；
- `content-audit` 默认先安全修复（`agent.scheduler.content-audit.repair=true`，
  可设 false），再审计并对剩余问题告警；
- 测试 1794 → 1797。

**执行记录（同日）**：新增账户库 `index_repair_log`（本地 V605 / cloud V5）；
`IndexRepair.apply` 逐动作记录 runId/动作/剩余 issue，`history(accountId, limit)` 可查；
记录失败只 WARN，不改变修复结果。

### 修复记录查询接口与前端（2026-11-13）

- `GET /api/content-index/repairs?limit=100`：当前账户的 `index_repair_log`；
- 前端 `/content-index`：表格展示时间/动作/对象/详情/剩余 issue，支持刷新；
- OpenAPI 快照与路由数同步（128 条）；前端构建通过；
- 测试 1797 → 1798。

### 修复记录分页与动作筛选（2026-11-13）

- `GET /api/content-index/repairs?limit&offset&code` 返回 `total/limit/offset/codes`；
- `IndexRepair.historyPage` 走账户库 `LIMIT/OFFSET`，按 `action_code` 过滤；
- 前端 `NPagination` + `NSelect` 动作筛选，服务端分页；
- 测试 1798 → 1799。

### 文档/报告索引 JSONL 导出（2026-11-13）

- `GET /api/content-index/documents/export` 与
  `GET /api/content-index/reports/export`；
- 输出 NDJSON，默认元数据 + 正文对象键，`includeBody=true` 内联正文；
- 仅当前请求账户；前端 `/content-index` 增加导出按钮；
- 路由 128 → 130，测试 1799 → 1800。

### 索引导出增强（2026-11-13）

- 文档：`fields` 裁剪、`kind` 筛选、`format=jsonl|json`、`gzip=true`；
- 报告：`fields` 裁剪、`indexed` 筛选、`format`、`gzip`；
- `includeBody=true` 才输出正文；gzip 加 `Content-Encoding: gzip` 和 `.gz` 文件名；
- 测试 1800 → 1801。

### 索引导出分页与时间范围（2026-11-13）

- `limit` 默认 1000、最大 5000，`offset` 非负；
- `from`/`to` 支持 ISO instant 或 `YYYY-MM-DD`；文档按 `fetchedAt`，
  报告按 `createdAt`，`from` 含、`to` 不含；
- JSONL 响应头 `X-Total-Count/X-Limit/X-Offset/X-Has-More`，JSON 带同名元数据；
- 测试 1801 → 1802。

### 决策账本质量语义与 pending 到期视图（2026-11-13）

- 本地 V606 / cloud V6 给 `decision_ledger` 增加 `quality/coverage/quality_reason`；
- 诊断按有效分析师覆盖与 degraded 标记计算 `OK/PARTIAL/DEGRADED/FAILED`，失败/降级/
  未知质量不进入 `LedgerStats` 胜率与校准；`confidence=0` 只为未知置信度，
  仍参与方向胜率/收益，但不进入平均置信度与校准；
- `GET /api/ledger/pending` 返回待回填决策的 `dueDate/maturity/quality`；
- 测试 1802 → 1809。


### 准确率统计与报告接入质量语义（2026-11-13）

- `LedgerStats.Summary` 与 `/api/ledger/stats` 增加 `qualityCounts`、
  `unknownConfidenceRows`：失败/降级/未知质量只计数、不进入胜率与校准；
- PM 档案 `/api/pm/{style}` 的时间线补 `quality/coverage`，`summary` 补
  `excluded/qualityCounts/unknownConfidence`；`PmProfile` 的 `verdict` 说明被排除条数；
- 口径拆成两层：方向胜率/收益只看质量；平均置信度与校准还要求 `confidence>0`。
  `confidence=0` 是“未知置信度”，不是“未判断”；
- `get_track_record` 输出质量分布和未知置信度条数；
- 修复 `AttributionStore.backfilledDecisions` 未读回 `quality/coverage` 的缺陷，
  防止失败样本以默认 `OK` 混入统计；
- 测试 1809 → 1813。


### 准确率报告页与 TUI `/report`（2026-11-13）

- 前端新增 `/reports`：概览卡、质量分布、策略/持有期命中率、置信度校准、
  待回填摘要与口径说明；空态明确“暂无可统计样本”，不显示 0%；
- 缺失比率显示 `—`；方向命中与超额命中分列；样本不足打标签；
- 顶部导航增加「报告」入口；前端构建通过；
- TUI 增加 `/report`（别名 `/accuracy`），通过 `TuiPanels.accuracyReport`
  复用同一组接口与口径，输出定宽文本；
- 不改后端路由、表结构与前端依赖；测试 1813 → 1816。


### 产品命令总线：CommandDescriptor / CommandBus（2026-11-13）

- 新增 runtime 契约：
  - `CommandDescriptor`（id/label/description/whenToUse/schema/sensitivity/costTier/idempotent）；
  - `CommandBus`（descriptors / execute）、`CommandHandler`、`CommandResult`
    （结构化 data + Agent 文本）；
- `SimpleCommandBus` 在 app 组合根注册；`CommandHandlers` 暴露
  `GET /api/commands` 与 `POST /api/commands/{id}`，写命令需 `confirm=true`，
  账户只来自 `RequestContext`；
- `CommandAbility` 把命令声明映射成 Agent Tool；`ledger_backfill` 使用
  `Sensitivity.WRITE`，继续走既有审批闸；
- 注册三个命令：`ledger_backfill`（写）、`refresh_calibration`（只读重算）、
  `export_accuracy_report`（只读生成 Markdown）；
- `/reports` 增加「回填到期决策」「刷新校准」「导出报告」按钮；TUI 增加
  `/backfill`、`/calibrate`、`/export`；Agent 侧通过 `CommandAbility` 暴露同名 Tool，
  三端共用同一个 `CommandBus`；
- 导出命令把完整 Markdown 放在 `toolText` 给 Agent，`data.content` 给 Web/TUI；
- 新增能力池 `commands`；路由 131 → 133；测试 1816 → 1829。


### 诊断可靠性：拒答备份 fallback 与真实/回测分栏（2026-11-13）

- `LlmClientDefault` 在**主网关内容拒答**时切到 `LLM_BACKUP_URL` 的备份客户端；
  连接级失败的原 fallback 保留，这次补的是 HTTP 200 拒答路径；
- 备份仍失败时 `AnalystBase` 写 `error_role_*` + 降级文本，质量门/完整性摘要
  继续把它列为缺失维度，不把失败伪装成正常中性结论；
- `LedgerRow` 增加 `source`；`LedgerStats` 默认只统计 `diagnosis`，
  `compute(account, "backtest")` 单独统计回测；
- `/api/ledger/stats?source=diagnosis|backtest`；Web 报告页加来源切换，
  回测样本不显示真实待回填；
- `refresh_calibration` / `export_accuracy_report` 增加 `source` 参数；
  Web/TUI/Agent 共用；TUI 支持 `/report backtest`、`/calibrate backtest`、
  `/export backtest`；
- 测试 1829 → 1836。


### 单端口 SPA 深链 fallthrough（2026-11-13，R12 已由 Freeway 原生 fallback 替代）

- 后端新增 `SpaFallbackHandler`，显式映射前端 history 路由：
  `/chat` `/backtest` `/batch` `/sector` `/reports` `/content-index` `/settings`；
- 深链返回 `frontend/index.html`；`/api/**` 未知路由仍 JSON 404，
  `/assets/*` 等带扩展名资源缺失也 404；
- 不用根 wildcard：Freeway `RouteIndex` 不允许根节点同时有 literal 和 wildcard；
  前端新增顶层路由时要同步 `SpaFallbackHandler.PATHS`；
- 路由 133 → 140；测试 1836 → 1839。


### SPA 路由同步校验脚本（2026-11-13，R12 已删除）

- 新增 `scripts/check-spa-routes.sh`：解析前端 `router/index.ts` 的顶层 history
  路由与 `SpaFallbackHandler.PATHS`，双向比对；
- 漏改/多出路由均非零退出，并打印需要同步的两个文件；
- `--fix` 补前端漏掉的路由；`--fix --prune` 才删除后端多余路由，
  `--prune` 单独使用返回 2；
- 新增 `scripts/check-spa-routes.test.sh` 覆盖 6 条行为用例，并绑定 `mvn verify`；
- 已绑定根 `pom.xml` 的 `verify` 阶段；测试 1839 保持，脚本自身可单独运行。


### 分析师失败缓存隔离（2026-11-13）

- `AnalystCache.Entry.usable()` 统一判断失败态：空摘要、`confidence<=0`、
  「暂不可用 / retry exhausted / 模型拒答 / LLM 超时」等；
- 读取旧缓存时命中失败态按未命中处理并打日志；写入时直接拒绝，避免当天复用；
- 失败仍由 `AnalystBase` 写 `error_role_*` + 降级文案，质量门/完整性摘要可见；
- `analyst_policy` 的拒答 fallback 已在前一轮接入；真实 `LLM_BACKUP_URL` 当前为空，
  `retry exhausted` 仍需配置备份网关后复测；
- 测试 1839 → 1841。


### analyst_policy 备份网关 fallback 验证（2026-11-13）

- 本地 LLM stub 临时双网关：主网关 policy 拒答、备份网关正常返回；
- 实测主网关 `REFUSED:policy` → 备份网关 `OK:policy`，诊断结果
  `analyst_policy.summary=桩输出`、`confidence=50`，节点归因 `analyst_policy ok=1`，
  决策质量 `OK/coverage=7`；
- 验证数据仅用于本地 stub；已清理 3 条测试诊断、节点/角色/缓存/历史/报告，
  真实账户恢复 35 条决策、0 条回填；
- 真实 `LLM_BACKUP_URL` 当前仍为空；生产启用前需配置实际备份网关并复测
  `retry exhausted`；本次无生产代码变更。


### 回测样本接入与置信度单位修正（2026-11-13）

- 实际回测：`momentum`，2024-01-01 → 2024-06-30，117 个交易日；
- `BacktestLedgerWriter` 写入 35 条 `source=backtest`，全部回填；
- HTTP：`/api/ledger/stats?source=backtest` 35 条、方向命中 45.7%、超额 17.1%；
  TUI `/report backtest` 输出同样数据；
- `/reports` 单端口 200，回测分栏可读取上述统计；
- 修复 `LedgerStats.Bucket.avgConfidence` 单位：统一为 0–1，前端/TUI/导出
  显示 `84.2%`，不再出现 `8417.7%`；
- 清理回测触发的诊断 `backfilled_at`，真实诊断恢复 35 条待回填；
- 测试 1841 → 1842。


### CommandBus：来源、审计与幂等（2026-11-13）

- `CommandInvocation`（origin WEB/TUI/AGENT + idempotencyKey）成为统一调用；
- 账户库新增 `command_audit`（本地 V607 / cloud V7）与 `CommandAuditStore`；
- `SimpleCommandBus` 对 `idempotent=true` 命令按账户+命令+键重放首次结果；
- Web/TUI 发送 `X-JJ-Command-Origin` / `Idempotency-Key`，Agent Tool 记录 AGENT；
- `GET /api/commands/audit` 查看当前账户审计；
- 真实 HTTP 复测：TUI 来源导出命令同键只产生一条审计，第二次重放；
- 路由 140 → 141；测试 1842 → 1845。


### CommandBus：并发幂等与审计查询（2026-11-13）

- 幂等改为 `command_audit` 唯一索引的原子占位（RUNNING 行）：
  并发同键只有一个执行者，其余 Busy/完成后重放；
- 30 分钟 RUNNING 视为崩溃遗留并允许接管；
- `GET /api/commands/audit` 增加 `limit/offset/origin/command/status` 过滤，
  返回 `total/limit/offset/count`；
- 新增并发同键与审计过滤测试；路由保持 141；测试 1845 → 1847。


### 命令审计过期清理与分页（2026-11-13）

- `cleanup` 定时任务按 `agent.command.audit.retention-days`（默认 90 天）
  逐账户清理 `command_audit`；`<=0` 关闭；
- 审计查询返回 `hasMore` / `nextOffset`，与 `limit/offset`、`total` 配合分页；
- 新增过期清理测试；路由保持 141；测试 1847 → 1848。


### 命令审计按来源/状态筛选（2026-11-13）

- `GET /api/commands/audit` 支持 `origin`（WEB/TUI/AGENT）与 `status`
  （RUNNING/OK/PARTIAL/FAILED/NEEDS_APPROVAL/DENIED）过滤；
- TUI 新增 `/audit [origin] [status]`，用同一审计接口展示来源、命令、状态、消息；
- 验证：`/audit TUI OK` 实际输出 1 条 TUI/OK 审计；
- 路由保持 141；测试 1848 → 1849。

**边界**：正文缺失/哈希字符数不一致/孤儿文档正文不自动修复；安全修复不删除未知正文。

**边界**：cloud 当前用 PG 存字节作为对象存储兜底；接 S3/OSS 时只替换
`ObjectStoragePort` 实现，不改 Inbox 调用方。


### local 可用性修复（2026-11-14）

- `/api/data/readiness`：`allFiveReady` 改用缺口并集，`flowFresh` 改看最新一条，
  `allFiveFresh` 改为逐只计算；本机实测由 `-5500` 恢复为 4；
- `/api/batch/status`：重启后从 `scores.jsonl` 恢复真实 `totalScored`，本机由 0
  恢复为 4984；软链悬空时返回 `idle`；
- `$JJ_HOME/config.json`：配置与账户/日志使用同一私有根，`bin/backend.sh` 端口探测同步；
- `bin/backend.sh start`：缺前端目标时自动从 `jujin-agent-frontend/dist` 嵌入，
  无 dist 时明确提示 `frontend not built` 的后续命令；
- `/api/datafeed` 健康探测缓存 30 秒；本机连续请求 20.7s → 1.6ms；
- 测试 1854 → 1860，`mvn -o -DskipFrontend=true verify` 通过。


### 板块采集降级与熔断（2026-11-14）

- 东财 `clist/get` 当前路径未变，但在非浏览器请求上下文直接断连接；同一 host 的
  `stock/get`、`slist/get` 正常，浏览器板块页上下文可返回数据；
- `SectorCollector` 增加 5 分钟短熔断；采集失败/行业或概念缺类型时调用
  `SectorDerivedService`，启动 warm-up、定时任务、手动采集使用同一降级路径；
- `/api/sectors/trend`、`/api/sectors/acceleration` 增加 `asOf/stale/staleDays`，
  东财为空时可读取 `derived` 并返回实际来源；
- 新增熔断/新鲜度测试；测试 1860 → 1865，`mvn -o -DskipFrontend=true verify` 通过。


### stock_info 行业/概念补全（2026-11-14）

- 东财 `slist/get` 的 `f19` 可区分地域/行业/概念；`StockInfoEnricher` 用它同时
  补全 `industry` 和 `conceptTags`，概念为空时回退 Fuyao；
- `stock_info.jsonl` 现在能持久化非空行业和概念；`peekCacheAny` 让离线派生不受
  在线缓存 TTL 影响；
- 实测 10 只自选富化后，derived 产出 56 个概念 + 1 个行业；启动 warm-up 可复用；
- 新增 `SignalDataClient`/`StockInfoEnricher` 测试；测试 1865 → 1868，
  `mvn -o -DskipFrontend=true verify` 通过。


### P0 模型响应/流式/错误/健康检查（2026-11-14）

- 删除 `AgentTurn`，以 `AgentReply` + `AgentToolCall` 作为唯一模型响应/工具调用类型；
  增加内容块、引用、模型停因和 usage；
- 流式解析保留 finish_reason 后的 usage 帧；usage tracker 增加 cache creation/
  server tool 计数；新增结构化 `LlmApiException` 和状态码重试策略；
- `LlmHealthProbe` 通过 `/models` 验证 provider/key；`/api/analysis/health` 返回
  `llmStatus`；`jujin-gateway` 增加鉴权 `GET /v1/models`；
- 非流式缺 finish 按 `PROTOCOL`；Agent 非流式回合重试空正文/可重试错误，最终
  AgentReply 使用最后一次响应的 finish/usage；流式未吐字时 NETWORK/5xx/429 可
  回退非流式，401/中断/协议错误不回退；
- 取消/断连对齐：线程中断统一 `INTERRUPTED`；流式逐行检查中断、下游消费者失败
  按中断处理；空流首帧前断开按 `NETWORK`，已吐字后断开按 `INTERRUPTED`；
  finish 后尾部断开保留完整 AgentReply；模型返回后检查取消，停止回合记 ABORTED；
- 工具调用映射对齐：非流式完整数组按数组位置作为调用序号，重复 index 不再合并；
  `tool_calls` 形状非法统一 `PROTOCOL`，流式不再落成 `NETWORK`；空正文+畸形
  `tool_calls` 不再重试空正文；坏参数调用两条路径都保留；
- 测试 1868 → 1913；gateway 集成测试 4 通过。

### cloud 部署拓扑：Nginx → BFF → Agent（2026-11-14，R27 收敛）

- `jujin-agent-cloud` 增加 `freeway-cloud` 依赖；当前部署只加载 freeway
  `CloudModule` 的通用能力，不启用注册/发现；
- 入口由 Nginx 承担，BFF 用 `BFF_AGENT_URL` 固定直连 Agent；多副本时由 Nginx
  静态 upstream 配置，不引入 Fleet；
- 原 jujin 云装配模块更名 `AgentCloudModule`，避免与 freeway `CloudModule`
  同名；`CloudApp.modules()` 为唯一组合根；
- 完整 cloud 入口鉴权装配测试保留；注册中心相关测试随 Fleet 移除。

### P1 引用来源、max_tokens 未完成语义、可用轮次（2026-11-14）

- `AgentCitationRegistry` 解析 `annotations[]`（嵌套 `url_citation`）与
  `citations[]`，规范化后按 URL 去重（www/大小写/UTM/fragment/query 顺序）；
  流式/非流式都写入 `AgentContentBlock.Text.citations`；
- `AgentCitation` 增加站点/发布时间/摘要/正文起止位置；本地证据从
  `EvidenceLedger` 的 URI host、日期、摘要补齐，并计算最终文本里的 `[E#]` 区间；
- 对话来源卡片展示标题/站点/日期/摘要；存档报告 HTML 用 `renderWithCards`
  从 `DocumentStore` 解析 sources，渲染来源卡片；
- `/api/chat` 与 `model_responded` 事件透出引用，Web 答案下方展示来源；
- `AgentLoop` 对 `max_tokens` 使用显式 `StopReason.MAX_TOKENS`，不执行截断的
  tool_calls，不伪装 `MODEL_DONE`；有文本时客户端 `incomplete=true` 且可续写，
  无文本才按失败处理；
- `TurnExecution.historyFor` 只保留成对的用户/助手轮次；连续 user 成组保留，
  孤立 assistant 与末尾未回答 user 丢弃，摘要前缀保留；
- assistant message 带 `stop/kind/usable`；无正文失败/停止写 `assistant_status`，
  历史过滤器据此丢弃其 user；refusal/模板/错误/`MAX_TURNS` 不进上下文，
  `MAX_TOKENS` 标 `INCOMPLETE` 但可继续；
- `latest_reminder` 不单独建角色：`ChatPrompt.build` 每轮重建动态上下文；
- chat 每轮从上一轮最大 E# 继续建 `EvidenceLedger`，经 `EvidenceAwareAbility`
  传给 web_search/web_fetch/doc_search；`[E#]` 跨工具、跨轮递增并进入 citations；
- 最终引用统一：`TurnExecution.Result.finalReply` 是包含
  provider 引用 + 本地 E# 的 `AgentReply`，`Result.citations` 与它同源；
- 多轮稳定：assistant citations 随 message 事件持久化，历史 API 可回放；
  新轮从历史 citations / evidence 事件最大 E# 继续，会话全局递增；失败轮次也会
  写 evidence 事件保留编号；模型历史剥掉旧标记；同一 URI 在当前账本内复用编号；
- chat 自动续写默认开（`agent.auto-continue`）：只续写有正文、无工具调用的
  `MAX_TOKENS`，最多两次；JSON（含围栏）与搜索结果/工具正文不续写；前缀重叠
  去重、usage 累加、失败保留半截；真实 `mimo-v2.6-flash` 冒烟已跑通
  （3 次调用、首轮 111 字符合并为 210 字符）；经 BFF 签发 gateway token 的
  gateway → provider 链路也跑通（108 → 296 字符）；默认构建跳过该 live 测试；
- 已存报告列表/详情 API + `/reports/saved` 页面，详情返回来源卡片；ChatView
  加载历史 citations，并把正文 `[E#]` 渲染成可点击行内引用；
- 同上下文提示稳定、变化只污染动态尾部；模板消息不进入跨轮历史；
- 测试 1913 → 1965；`mvn -o -DskipFrontend=true verify` 通过。
