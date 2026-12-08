# 重构进度与上下文（截至 2026-11-21）

> 这份文件的目的：**新开会话时先读它**，不必重新翻代码与历史。
> 只保留当前基线、守卫边界、最近一轮、剩余与必须记住的约束；
> 更早的轮次与阶段日志在 `docs/archive/refactor-state-history.md`（按需检索，不必通读）。

---

## 0. 当前基线

| 项 | 值 |
|---|---|
| 模块数 | 19（`runtime / effects / storage / indicators / session / content / ledger / account / market / quant / judgment / llm / assess / abilities / harness / server / app / cloud / cli`） |
| 测试 | `mvn -o -DskipFrontend=true verify` BUILD SUCCESS（数量见构建输出；3 skipped）；覆盖构建护栏 + 上下文压缩离线评测 + 启动守卫 |
| 架构断言 | `scripts/check-retired.sh`（退场符号 + 模块依赖方向）、`scripts/check-deps.sh`（pom 声明 ↔ 实际引用）、`scripts/check-packages.sh`（quant 包依赖 DAG + 端口化债务**零容忍**）、`scripts/check-cycles.sh`（包级互相 import）、`scripts/check-unused-deps.sh`（外部依赖声明了却不用）、`check-packages` ⑦（长活的唯一落点：`full(` 只许在 RunService、abilities 不得裸建线程）、`check-packages` ⑨（提示词装配的唯一落点：`PromptRules` 与 `SystemPrompts` 调用都只许在 `assess/render`，且 render 里装配点 ≥8）、`check-packages` ⑩（图机 `flow` 不得 import 任何节点实现；装配器不得逐个认识分析师）、`check-packages` ⑪（提示词**正文**只许在 `assess/render`，节点包里一个 text block 都不许有）、`check-packages` ⑫（业务日期只来自注入的 `Clock`，`judgment` 与 `assess/store` 不得直接 `LocalDate.now()`）、
`scripts/check-format.py`（行尾空白/EOF）、`scripts/check-pom-versions.py`（模块 pom 无字面版本）、`scripts/check-docs.py`（README/AGENTS 受控数字与代码一致）——都绑在 `verify`；**各自的误报边界见下文「五道守卫」** |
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


## 1. 守卫边界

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
清理后：只有 `jujin-local-app` 以 **test** 作用域声明它（唯一消费者是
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

1. `bin/jujin.sh` 的模块清单早就过期了 —— 还列着已不存在的 `jujin-agent-script`，
   又漏了上次拆出来的 `jujin-local-storage`。这两行一执行就 `mvn -pl` 失败。
2. `check-deps.sh` **不能**把 `storage` 放进 `MODULES`：它和 `data` 共用
   `com.jujin.agent.market.*` 包名（拆包不拆命名空间），前缀判定会把它自己当成
   "引用了 data 却没声明"。这条边界交给 Maven（模块环直接编译失败），脚本里已注明。


## 2. 最近一轮：R67 审计修复（2026-11-18）

- `WebFetcher` 改为 `Redirect.NEVER` + 逐跳 SSRF 复查 + `InputStream` 有界读取（5MB 硬上限）；
- `/api/runs/*` 与 `run_status/run_result/run_cancel` 按 `RequestContext` 账户校验；结果对象 key 改为
  `runs/<accountId>/<runId>.md`（旧 key 只读兼容）；
- cloud 新增 `PostgresRunStore`（V20）：deep_diagnosis 的 run 状态跨副本共享；
- P0-3 收口：新增 `JobStore` 端口（local `FileJobStore` → `runtime/jobs/`，cloud `PostgresJobStore` + V25 `cloud_job`）；
  回测/批量评分/因子预计算/数据回填的进度、运行标志与取消全部落共享状态；
  `/api/backtest/progress`、`/api/batch/status`、`/api/precompute/status`、`/api/data/backfill/progress`
  可在任意副本查询，跨副本取消在执行边界生效；启动钩子 `agent.jobs.sweep` 把残留 RUNNING 改成 INTERRUPTED；
  执行仍在本副本，分布式互斥与结果正文共享留待下一轮；
- **Cloud durable run queue（2026-12-01）**：新增 `RunJobDispatch` runtime 端口、
  `cloud_run_job`（V26）与 `CloudJobRunner`；API 的 `deep_diagnosis` 通过
  `PostgresRunJobSubmission` 在同一事务里创建 `cloud_run` + `cloud_run_job`，
  `CloudRunnerApp` 用 `FOR UPDATE SKIP LOCKED` 领取、租约心跳、重试/完成，
  API 重启不再盲清理共享 run/job 状态；跨进程取消由 Worker 轮询共享 `CANCELLED`
  后在 DAG 节点边界协作停止；`backtest` 也已接入同一 generic `CloudJobHandler`
  与 `cloud_run_job`，local 仍走 inline，业务编排只有一份 `BacktestJobService`；
  backtest 的 `cloud_job + cloud_run_job` 由 `PostgresJobStoreSubmission` 同事务提交；
  `batch-score` 已接入同一 generic handler，并通过 `BatchScoreRepository` 把评分结果
  从 Worker 本地文件迁到 local 文件 / cloud 对象存储两种适配器；backtest 结果正文
  也通过 `BacktestResultRepository` 共享（local 文件 / cloud 对象存储），API 不再读 Worker 本地盘；
  `PostgresFactorStore` / `PostgresMarketSnapshotStore`（V27）把预计算因子、技术指标、
  每日快照、市场上下文和口径标记迁到共享 PostgreSQL，local 仍使用原 PrecomputedFactorStore；
  `precompute` 全量任务已接 `JobStoreSubmissionPort` + `PrecomputeCloudJobHandler`；
  `data-backfill` 已接 `DataBackfillCloudJobHandler` 与 durable queue；
  公共数据迁移 Phase 1a/1b：V28 增加 `cloud_data_ingest/cloud_data_version/cloud_fin_data`，
  V29 增加 reference payload / sector 版本表；`ReferenceSqliteImportApp` 支持
  SQLite `reference.db` staging 导入并原子 promote；cloud 财报/新闻/公告/估值/
  两融/资金流/一致预期/板块读路径切到 PostgreSQL active ingest；
  V30 增加 `cloud_bars/cloud_adj_factor/cloud_daily_universe`，`QuoteSqliteImportApp`
  支持 SQLite `quote.db` 导入，cloud `KlineReadPort` 切到 `PostgresKlineStore`；
  V31 增加 factor v2 compact / catalog 版本表，`FactorSqliteImportApp` 校验 caliber
  后导入，cloud `PostgresFactorStore` 优先 active version；precompute 通过
  `FactorWriteSessionPort` 将 factor/tech 写入独立 staging 后原子 promote，失败保留旧版本；
  `KlineWritePort` 已接入 `MarketBarIngestor`/`DataCollector`，cloud 写入
  `PostgresKlineWriter`（active ingest），local 仍写 `KlineStore`；
  `AdjFactorWritePort` 已接入腾讯 K 线、复权因子重推与校验链路，cloud 写入
  `PostgresAdjFactorWriter`，local 仍写 `AdjFactorStore`；
  `NewsWritePort` / `AnnouncementWritePort` 已接入新闻/公告采集与事件回填，
  cloud 写入 `PostgresNewsStore` / `PostgresAnnouncementStore` 的 active ingest；
  `ValuationWritePort` / `MarginWritePort` / `FundFlowWritePort` /
  `ConsensusWritePort` / `SectorWritePort` 已接入对应采集器，cloud 写 V29 active ingest；
  `CloudDataRetention` 支持按 dataset 保留 active + 最近 N 个 ingest，清理旧行与账本；
  `FactorArchiveImporter` 导入 `factor.archive.<year>`，`PostgresFactorStore` 按日期年份
  在活动版本与归档年份之间路由；`CloudDataRetention` 扩展 archive/dry-run，
  `CloudBarPartitionManager` 在写入前滚动 `cloud_bars` 年分区；
  `CloudStorageStats` 提供 dataset/ingest/分区/对象容量概览；`ScheduledTasks.cleanup`
  通过 `PublicDataMaintenancePort` 自动调用 cloud `CloudDataRetention`；
  `CloudBarPartitionMigrator` 支持 default 年数据 dry-run/事务迁移到年度分区；
  `CloudStorageStats` 接入文件对象审计；`cloud_object.content` 迁移为 BYTEA；
  live ingest 使用 PostgreSQL advisory lock 跨副本唯一化；DataBackfill/Readiness
  剩余 Kline/reference 读取改为端口；基本面在线 append/patchLatest 走
  `FundamentalStorePort` → PostgreSQL active ingest；
- P1-4 收口：LLM 历史重放改为异步 run（`diagnosis.replay`，复用 RunStore），
  路由移出 `/api/backtest`（改为 `/api/diagnosis-replay/*`）；提交前按"股票数 × 交易日"
  估算并限制总预算 60 次完整诊断；结果 JSON 落对象存储，状态/取消跨副本可见；
- P1-8 收口：运行时配置只读容器 `SymbolSource`；`AGENT_SCHEDULER_*` 改为
  `SchedulerEnvAliases`（配置链的一层），删除 `TickFlowClient` 无参构造与
  `AnalystRuntime` 的 static `EnvCascade`；分析师预算 / LLM 并发槽位改由启动钩子
  `analysis.runtime-config` 初始化；`BootstrapConfig` 收敛启动期环境读取，
  新增 `ConfigSourceGuardTest` 守住例外清单；
- P2-1 收口：`App.vue` 的全局 `:deep` 已在 R67 首批改为普通选择器；新增前端样式守卫
  `jujin-webui/scripts/check-vue-styles.mjs`（接入 `npm run build` 与 Maven
  `frontend-style-guard`），非 scoped 样式里再出现 `:deep/:slotted` 直接构建失败；
- P2-2 schema 层收口：`docs/openapi.json` 改为由路由表 + `ApiContracts` 生成，含
  components/参数/请求体/响应/ErrorBody；160 条操作中 151 条已建模，其余 9 条全部是
  非 JSON 路由（SSE/CSV/HTML/文本），按真实媒体类型输出；新增 OpenAPI 快照、覆盖率
  棘轮与 11 组真实响应一致性抽样；
  前端请求统一走 `src/api/client.ts`，响应类型由 `npm run gen:api` 从快照生成
  `src/api/generated.ts`（108 个 schema），`check:api-types` 绑进构建；store 与视图
  不再手写重复 DTO；handler DTO 化见下条（搜索/指标/metrics 三组已收口）；
- P2-2 handler DTO 化（2026-11-19，第二批）：搜索 / 指标 / metrics 三组响应体从
  `Map<String,Object>` 换成 DTO —— `web.dto.SearchViews`、`web.dto.MetricsViews`（系统指标与
  llm/debate/invalidation/channels/tool-freshness 五条子指标）、`indicators.IndicatorViews`
  （每类指标一个 Row，只有自己的列；未知指标仍是 200 + `error` 说明，与旧行为一致）；
  `ApiContracts` 补 21 个 component + 10 条操作（coverage 54→64，unmodeled 100→90）；
  前端指标/搜索/监控视图改用生成类型（`IndicatorSeries` / `SearchResponse` / `ToolFreshnessReport`），
  不再手写第二份接口。真实端点已逐个 curl 核对（含未知指标与空数据形态）；
- P2-2 handler DTO 化（2026-11-19，第三批）：**调度 + 数据运维 + 记忆列表**。
  `web.dto.ScheduleViews`（系统任务状态/手动触发/进度、用户定时任务列表/创建/暂停/恢复/取消/
  手动运行/运行历史）、`web.dto.DataOpsViews`（采集五分支同一 record、覆盖统计、新鲜度、
  就绪度、回填启动/进度/停止）、`web.dto.MemoryViews`（`MemoryList.entries` 由 freeform 改为
  具名 `MemoryEntry`）；`ApiContracts` 补 26 个 component + 15 条操作（coverage 64→79，
  unmodeled 90→75），顺带修正 backfill 契约：启动响应没有 `running` 字段（旧契约写成了必填）。
  新增 `DataOpsViewsTest` 钉住覆盖率四舍五入、缺口 20 条截断与"零股票没有 coverage"；
  前端 `gen:api` 重生成（108 schema），`npm run build` 绿；真实端点逐个 curl 核对；
- P2-2 handler DTO 化（2026-11-19，第四批）：**记忆单条 + 心法 + 命令 + 维护**。
  `web.dto.MemoryViews` 补 `Detail`/`ReflectResult`（复盘响应回传复盘后的当前条目，不再是
  两种形状）；新增 `web.dto.PlaybookViews`（列表/生成/验证/生效/撤回，null 取代 0/-1 哨兵）、
  `web.dto.CommandViews`（目录/执行/审计）、`web.dto.MaintenanceViews`；
  顺带修掉 `ledger-backfill` 把 `JsonUtils.toJson` 结果交给 `sendJson` 的二次编码 bug；
  `Schemas` 增加 `mapOf`（`additionalProperties` 带值 schema），`LedgerStats.qualityCounts`
  与 `PlaybookList.entries` 不再 freeform；`ApiContracts` 补 17 个 component + 12 条操作
  （coverage 79→91，unmodeled 75→63），棘轮下限从 54 抬到 91；
  `ApiSchemaConformanceTest` 增加命令目录/心法列表/单条记忆三组真实响应抽样，
  `SchemasTest` 钉住字典渲染与 `$ref` 收集；前端 `gen:api` 重生成（125 schema），
  `HomeView`/`ReportsView` 改用生成类型，`npm run build` 绿；
- P2-2 handler DTO 化（2026-11-19，第五批）：**监控 + 行情细节 + 目录 + 剩余 freeform**。
  `web.dto.MonitorViews`（watch/analysis health/health-all/datafeed/analysis stats/
  strategy health/precompute readiness+tech-status/pulse）、`web.dto.MarketViews`
  （US/HK quote/batch/kline/watchlist、自选概览与保存、预警增删、对比、组合、情绪）、
  `web.dto.CatalogViews`（roles/abilities/tools）；CN/US/HK 行情序列化合并成同一份
  `Quote`/`Bar`，停牌时 volume 为 null；`/api/datafeed` 不再按 `detail` 分叉形状，
  `adapterCount` 修正为真实适配器数（旧值其实是主题数）；
  剩余 freeform 收口：`byType`/`adapters`/`byModel`/`byRole`/`policies`/`tasks`/`phases`/
  `sectorSnapshots`/`gapCounts`/`decisions` 改 `mapOf(...)`，`stockInfo` 建模为
  `StockInfoView`，三个请求体（回答/审批/回退）改为具名 schema；只剩 13 处开放载荷；
  `ApiContracts` 补 40 个 component + 28 条操作（coverage 91→119，unmodeled 63→35），
  棘轮下限 91→119；`gen-api-types.mjs` 支持 `additionalProperties` 值 schema
  （生成 `Record<string, T>`）；`ApiSchemaConformanceTest` 增加行情/K线/数据源/角色四组抽样；
  前端 `gen:api` 重生成（165 schema），`AppHeader`/`AgentView` 改用生成类型，构建绿；
- P2-2 handler DTO 化（2026-11-19，第六批）：**分析读模型 + 量化筛选 + PM 履历**，
  同时**清零 freeform**。
  `web.dto.AnalysisViews`（latest/history/batch/batch-status/compare/history-detail，
  历史行统一 `historyRow` 映射，`_fingerprint` 等内部字段不再出现在列表读模型）、
  `web.dto.QuantViews`（batch scores/selection aigu/strategy score/screen/sector trend
  + acceleration）、`web.dto.PmViews`（PM 履历：身份/时间线/校准/样本内外/统计/口径）；
  评分行保留 `aiguPattern`/`aiguFail`（分数排名 ≠ 实际可买）；
  `strategy/score` 的两种因子视角改为互斥字段（`factors` / `factorGroups`），另一侧为 null；
  `ApiContracts` 补 30 个 component + 13 条操作（coverage 119→132，unmodeled 35→22），
  棘轮 119→132；`Schemas` 增加 `anyJson`（OpenAPI 空 schema），
  freeform 从 13 处清零：开放载荷改为 `mapOf(anyJson(...))`，盯盘事件/复核、
  `pulse.lastDiagnosis`、回测结果列表改具名 schema；`AnalysisViewsTest`/`QuantViewsTest`
  钉住索引行映射与 aigu 判定；前端 `gen:api` 重生成（194 schema），
  板块面板与选股信号改用生成类型，构建绿；
- P2-2 handler DTO 化（2026-11-19，第七批）：**会话控制 + 画像/站点 + 内容维护**，
  也是最后一批 JSON 路由。
  `web.dto.SessionViews`（停止/继续/补充/工具授权/归档/恢复/永久删除；补充投递用
  steered/queued/turn/unknown/rejected 五态回执，失败也走同一外壳 + 稳定 code）、
  `web.dto.ConfigViews`（站点列表/保存/删除/试抓、画像写入）、`web.dto.ContentViews`
  （索引修复历史）；`ApiContracts` 补 19 个 component + 13 条操作（coverage 132→145，
  unmodeled 22→9）；棘轮 132→145；`ApiSchemaConformanceTest` 增加站点列表抽样；
  前端 `gen:api` 重生成（214 schema），站点配方与索引修复视图改用生成类型，构建绿。
  至此**所有 JSON 路由均已建模**，剩余 9 条全部是非 JSON（SSE/CSV/HTML/文本）；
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


## 2.5 按账户隔离 API 密钥（2026-11-19，已完成）

**目标**：多用户各自用自己的 key 与额度，不再所有人共用一份全局 secret。
本轮只隔离**密钥**；网关/模型/provider 仍是全局配置。

- 新表 `account_secret`：本地迁移 `db/schema/account/V609__account_secret.sql`，
  cloud `db/schema/cloud-account/V8__account_secret.sql`；
  `storage.db.AccountSecretsStore` 实现端口 `storage.secret.AccountSecretRepository`
  （app 不直连 `storage.db`，端口化守卫仍是零债务）。
- 仅 `LLM_API_KEY` / `WEBSEARCH_API_KEY` / `WEBFETCH_API_KEY` 允许账户覆盖
  （`AccountSecretKeys.PER_ACCOUNT`），其余键始终 Global。
- 解析规则 `app.settings.AccountSecretResolver`：账户值优先，未配置回落
  `SymbolSource`（`-D` > env > `FREEWAY_` > `config.json`）；账户库读失败 WARN + 回落全局。
- LLM：`runtime.identity.LlmAccountContext`（ThreadLocal，有界）在 7 个执行边界显式绑定 ——
  `TurnRunner` / `AnalyseGraph` / `TaskGraphDriver` / `AgentDiagnosis` /
  `ReflectionEngine` / `AnalystRuntime.begin/end` + `callWithinBudget` 重新绑定 /
  `MemoryExtractor`；`LlmHttpTransport.authorization()` 仍是唯一 Bearer 产出点，
  流式与健康探测自动生效。`_replay` 不绑定 → 用全局 key。
- 搜索/抓取：`WebSearch.search/ready(accountId)`、`FetchChannel.fetch/id(accountId)`；
  `WebAbility` 把账户放进 `EvidenceScope`，`EvidenceGateway` 用 `readiness(scope)` 判就绪；
  不同 key 的 provider 各自缓存（最多 8 个），避免连接池泄漏。
- 设置页：Global（6 键，写 config.json，重启生效；cloud 拒写 409）+
  当前账户（3 键，写账户库，立即生效）。HTTP 契约新增 `scope` / `accountId` /
  `cloud` / `immediate` 字段，OpenAPI 与前端类型已重生成。
- 测试：`AccountSecretsStoreTest`、`AccountSecretResolverTest`、`LlmAccountContextTest`、
  `LlmHttpTransportAccountTest`、`LlmHealthProbeAccountTest`、`WebSearchTest` /
  `FetchChannelAccountTest` 账户用例、`EvidenceGatewayTest` 作用域就绪、
  `ApiKeyStoreTest` / `SettingsHandlersTest` 双层隔离与 cloud 409、迁移账本 V609。

## 2.6 按账户配置 LLM 模型与网关（2026-11-20，已完成）

**目标**：每个账户可以各自选择 LLM 模型、provider/网关与备用网关；Web 搜索/抓取的
provider 与 base URL 仍全局。

- 新表 `account_setting`：本地 `V610__account_setting.sql`，cloud `V9__account_setting.sql`；
  端口 `storage.setting.AccountSettingRepository`，实现 `storage.db.AccountSettingsStore`。
- 账户可覆盖 `LLM_BASE_URL` / `LLM_BACKUP_URL` / `LLM_FAST_MODEL` / `LLM_DEEP_MODEL`；
  thinking 档沿用 deep。
- `assess.llm.LlmClientRouter`：无覆盖完全走 baseline；有覆盖按 endpoint 复用 sibling
  `LlmClientDefault`（保留 maxTokens/thinking/contextWindow/credentials）。HTTP/重试/流式/
  故障转移/并发信号量不变。缓存每档上限 8，仅关闭空闲 >10 分钟的条目。
- `app.settings.AccountLlmSettingsResolver` 实现 `LlmSettingsSource`、`LlmModelKeySource`、
  `LlmGatewayLookup`：账户值优先，Global 构造期快照；网关成对语义（改主网关不继承全局备用网关）。
- `DiagnosisFreshness` 按账户生效模型键重算指纹；`AnalystCache` 文件名加 modelKey 短哈希；
  `LlmHealthProbe` 缓存槽带 endpoint。
- `FetchChannel` 复用 LLM key 时按账户生效 LLM 网关判断，防止账户 key 发到无关网关。
- 设置 API/UI 双层：Global 10 行（密钥掩码、模型/网关明文）、账户 7 行；账户保存立即生效。
- 测试：`AccountSettingsStoreTest`、`AccountLlmSettingsResolverTest`、`LlmClientRouterTest`、
  `DiagnosisFreshnessAccountTest`、health/cache/fetch 账户用例、ApiKeyStore/SettingsHandlers
  17 字段与明文断言、迁移 V610。

## 2.7 窗口化 K 线回填（2026-11-20，已完成）

- `DataBackfillService` 改为异步 `start(...)`；HTTP 立即返回，前端「数据」页轮询。
- `kline_daily` 改为“窗口外层、代码内层、近→远”；窗口内 `nextIndex/cursor` 断点，
  进度 v2 持久化到 `runtime/backfill/progress.json` + JobStore。
- 旧窗口空历史记 `skipped`，不计失败；`fetchRawStrict` 区分网络故障（抛 IO）与无数据。
- 连续网络错误暂停为 `paused`（JobStore `INTERRUPTED`），可从断点续跑。
- 周/月线不再单独拉网络：`PeriodRebuildService` 从本地 raw 日线派生，
  `POST /api/data/periods/rebuild` 可局部重建。
- 单机 `data.warmup` 结束后自动启动 `kline_daily,periods,adjfactor`；cloud 默认关闭。
- 前端新增 `/data` 状态页；路由 156→157。

## 2.8 P0 agent 工具补齐（2026-11-21，已完成）

用户确认要补的 8 个工具，全部带完整 schema/description/whenToUse/sensitivity；
写工具走审批（`WRITE` + HITL），并加入 `ActionGrounding.STRUCTURED_TOOLS`（共 28）。

| 工具 | 能力 | 语义要点 |
|---|---|---|
| `get_price_history` | market | qfq 走 `KlineReadPort.query`、raw 走 `queryRaw`；日/周/月；默认 120 根、上限 500（超限截断并说明）；停牌/无数据明确说明 + 已有数据最新日期；代码/日期/周期/复权校验 |
| `get_fundamentals` | market | `FundamentalPort.queryHistory(code, asOf, 90, quarters)`，默认 8 期、上限 16；period_type 由报告期月份推断（标注“推断”）；无数据明确说明；源 0 值标注“可能未披露” |
| `list_holdings` | portfolio | 当前账户现金/持仓/成本/最新价/市值/浮盈亏；行情不可用的持仓按成本价估算并标注 |
| `record_trade` | portfolio | 虚拟组合手工记账（不接券商）；BUY/SELL、股数正整数、禁卖空/超卖、买入不得超现金、A 股费用模型；价格缺省用最新行情（取不到则明确失败）；失败不落盘；输出“虚拟组合，不接券商” |
| `list_alerts` | market | 当前账户价格预警（代码/名称/目标价/方向/是否触发） |
| `create_price_alert` | market | above/below + target>0；相同（代码+方向+目标价）幂等不重复写 |
| `cancel_price_alert` | market | 按代码删除该账户全部预警；没有时明确失败，不静默成功 |
| `cancel_task` | backtest | RUNNING → 请求取消（下一个交易日边界生效）；DONE/FAILED/CANCELLED → 无需取消；未知 runId 明确失败；同时覆盖 full 深挖 |

- 接线：`MarketAbility` 注入 `KlineReadPort`/`FundamentalPort`/`AlertService`（保留 4 参构造给旧测试）；
  `PortfolioPort` 增加 `recordTrade` + `Side`，`PortfolioService` 共用 CAS/费用/FIFO/save；
  `PortfolioCodec` 对 `reason=null` 兜底（此前会因 `Map.of` NPE 导致落盘失败）。
- 测试：`MarketDataToolsTest`、`RecordTradeToolsTest`、`CancelBacktestTest`，并更新工具清单/
  审批清单断言（`AbilityDeclarationsTest` 写工具 5→8，market 6→11，portfolio 2→4）。
- 全部验证使用临时 `JJ_HOME/JJ_DATA` 与临时组合文件；真实数据根未触碰。

## 2.9 P1 工具补齐（2026-11-21，已完成）

在 P0 基础上新增 7 个工具（仍挂现有能力，不新增 Ability 层），全部有完整
schema/description/whenToUse/sensitivity，并加入 `ActionGrounding.STRUCTURED_TOOLS`（共 35）。

| 工具 | 能力 | 语义要点 |
|---|---|---|
| `get_market_overview` | market | 只读本地指数 K 线（000001/399001/399006，index 命名空间）；默认最新可用日、每指数最多 3 天（上限 20）；缺失指数明确标注、不用 0；不发网络请求 |
| `get_sector_heat` | market | 已于 Phase 2 移除；板块强度改用 `sector_overview`（自算快照，不依赖旧 heat 服务） |
| `read_report` | report | 不传 reportId 时 `entries` 列出（空列表明确、limit 截断）；传 reportId 时 `bodyOf(accountId, mdKey)`，不存在/正文缺失明确失败；maxChars 默认 12000/上限 30000，截断标注；按账户隔离 |
| `data_quality_check` | dataops | 复用 `DataL0Check.check()`（与定时任务同一判据）；输出 summary + 每条规则违规数；只读 quote/reference |
| `schedule_set_enabled` | automation | `Schedules.pause/resume`；enabled=false 暂停、enabled=true 恢复；不存在/暂停失败/cron 无法排期明确 |

- 接线：`MarketAbility` 增加 `SectorHeatService`（保留 7/4 参构造）；`DataOpsAbility` 增加
  `DataL0Check`（保留 5/4 参构造）；`CapabilityWiring` 显式绑定 `DataL0Check`。
- `refresh_data` 的 fundamental/event/snapshot 已接线（2026-12-06，见 4.cp）；
  quote 路径保持不变。
- 测试：`MarketDataToolsTest`（大盘三指数/缺指数/日期越界/limit 截断、板块空/有数据/回退/缺失服务）、
  `ReportReadToolsTest`（空列表/list/read/截断/未知/正文缺失/账户隔离）、
  `DataOpsAbilityTest`（全过/违规/未注入）、`AutomationAbilityTest`（pause/resume 成功/不存在/排期失败）；
  更新工具清单与前缀黄金清单。
- 全部验证使用临时 `JJ_HOME/JJ_DATA` 与临时库；真实数据根未触碰。

## 2.10 P2 工具补齐（2026-11-21，已完成）

新增 3 个工具（均 READ，不进审批），工具总数 62：

| 工具 | 能力 | 语义要点 |
|---|---|---|
| `get_quotes` | market | 单只/批量/自选统一入口；给 `codes` 时只查行情、**不改自选**（账户隔离）；最多 50 截断；缺失报价逐只列明、不用 0；整批取不到/限流/网络异常 FAILED |
| `get_market_status` | market | `TradingCalendar.isTradingDay/adjustToLastTradingDay/adjustToNextTradingDay`；输出是否交易日/上一/下一交易日；market 可覆盖 CN/US/HK；不联网、不判断盘中开闭市；超出假日表覆盖区间给提示 |
| `get_model_health` | system（新） | 只读 `LlmHealthProbe.peek(accountId)`（60s 缓存，不主动联网）；`LlmCredentialSource` 判断 configured；输出 status/latency/detail、fast/deep 模型与 baseUrl；**绝不输出密钥**；无缓存 = UNKNOWN（未探测） |

- 接线：`MarketAbility` 新增两个工具（批量取数通过可注入的 `BatchQuotes` 便于离线测试）；
  新增 `SystemAbility` 并加入能力池（CapabilityWiring）；`ActionGrounding.STRUCTURED_TOOLS` 38。
- 测试：`MarketP2ToolsTest`（空自选/有票/显式 codes 不改自选/账户隔离/部分缺失/超 50 截断/
  全缺失与限流失败/无效代码；交易日/周末/节假日/市场覆盖/表覆盖提示/非法输入）、
  `SystemAbilityTest`（READY 缓存/未配置/无缓存 UNKNOWN/peek 不联网/不输出密钥/依赖缺失）。
- 全部验证使用临时 `JJ_HOME/JJ_DATA`；真实数据根未触碰。

## 3. 剩余

无必须项，也无"待做但排期"的项。

- **Cloud 内容/诊断：已收口（2026-12-06）** —— 板块采集+派生、一致预期、财报按需刷新、
  盘中报价/watch 最小链路、qfq 因子评估均已完成；没有阻塞项。后续增强只有
  前复权漂移定向重推（见 4.cn）和逐笔行情，不影响当前内容/诊断。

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
- **目标结构与迁移方案**：见 `docs/archive/target-structure-2026-11-11.md`（从 agent 的本质推出，
  不是排期承诺）。S1（`runs`）→ M2、S1b（取消即作废）、S2（`effects` 抽出）均已完成；
  目标结构的 S1–S6 已全部落地：
  - S5 的三处账户串味（诊断记忆/历史/预警）已分区到 `accounts/<id>/`，
    旧位置只在首次启动迁移；`MemoryCatalog.withRisk()` 为空，相关测试已绿。
  - 调度器的触发/定义分离已完成：`ScheduledTasks` 只留顺序、进度与通知，
    采集/预计算/评分/保留清理分别在 `MarketCollectionTasks`/`PrecomputeTasks`/
    `BatchScoringTask`/`RetentionSweep`。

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


## 4. 必须记住的约束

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


## 4.x 单机首启闭环（2026-11-20）

- 新增 `GET /api/setup/status`（默认零网络，`?probe=1` 才探测）与
  `POST /api/setup/llm/test`（不落库、不记录 key、防密钥外带）；路由 157→159。
- `setupRequired` 只镜像 LLM key 门禁；health/验证只做 `attention`，不阻塞聊天。
- Web 新增 `/setup`、首启条、ChatView 设置引导；`ApiError` 保留后端 `help`。
- TUI 新增 `/setup`、`/data-backfill`，状态栏使用 setup 缓存；Unix 启动器改用
  `jujin-local-cli` shaded jar（此前误用 app jar，TuiMain 根本不在里面）。
- `DataBackfillService` 空股票索引写失败终态并清理陈旧本地 RUNNING；`search_stock`
  区分“索引未加载”和“无匹配”。
- 启动器打印 `/setup` 提示；`JJ_HOME` 与脚本状态目录统一。
- 本轮不含安装器/自动更新；下一步再补安装包与开机启动。

## 4.y 板块/组合工具与 cloud 数据同步（2026-11-30）

- 已落地：`aigu_selection` / `batch_score` / `screen_stocks` / `list_sectors` / `sector_stocks` /
  `sector_overview` / `sector_trend` / `portfolio_attribution`；行业/概念反向索引、
  板块多窗口与时间序列、市值加权、行业中性、组合 Brinson 归因；工具 70→71。
- 2026-11-30 补资金与预期：`get_fund_flow` / `get_margin` / `get_consensus`（capital 能力），
  读 reference.db 的 `fundflow`/`margin`/`consensus`；工具 71→74。
- 2026-11-30 补估值：`get_valuation` / `industry_valuation`（valuation 能力），
  读 `valuation` 表；PE≤0 剔除、分位标样本区间、行业对比来自本地分类；工具 74→76。
- 2026-11-30 补事件采集：`CninfoClient.fetchByDatePage` 按日期批量拉全市场公告
  （巨潮，约 50 页/日）；`EventBackfillService` 后台回填（公告按日、新闻逐股限速 +
  全市场游标）；公告 `as_of` 改用**公告日**（旧实现写成采集日，已修）。
- 新增 events 能力：`stock_events`（公告+新闻时间线）/ `event_coverage` /
  `refresh_events`（后台回填入口）；工具 76→79、能力 17→18。
- 公告全量回填完成 2026-01-01 ~ 2026-11-24：413,181 行 / 398,000 个唯一
  (code, date, title) / 5,643 只；其中 268,360 行带巨潮官方类型（268,050 唯一），
  其余 144,821 行没有可映射业务码，读取时回退标题关键词；旧版重复行保留，
  事件工具按 code+date+title 去重并优先官方类型。
- 新闻全量完成：5,225 只 / 51,370 条（2026-11-09 ~ 2026-11-30），游标走完一圈后回到 2,020；
  上游限速下全量约数小时，可中断/续跑。
- 2026-11-30 事件影响：`event_impact`（按标题分类，统计 5/20/60 日收益、20 日超额、
  胜率、MAE20 与逐事件结果）；`sector_event_impact`（行业/概念成员事件汇总、分类统计、
  影响最大的个股事件）；工具 79→81。
- 2026-11-30 公告分类升级：`CninfoType` 按 `announcementType` 业务码映射巨潮官方分类
  （年报/半年报/权益分派/风险提示/特别处理和退市等），事件工具优先官方类型，
  旧空类型行退回标题关键词；新增 `sector_event_ranking`（按事件类别的板块排行，
  按 20 日影响/胜率/样本数排序）；工具 81→82。
- `sector_event_ranking` 支持 `weighting=equal|mcap`（总市值加权）与
  `neutralize=none|industry`（仅概念，减所属行业同类别事件的 20 日基准）。
- `sector_event_ranking` 增加 `classification=auto|official|title` 用于口径对比：
  2026-11-30 以 `category=风险`、行业、365 天实测，官方类型命中 2,253 只 / 278 个板块，
  标题关键词 2,578 只 / 313 个板块；头部排序差异明显（官方：电子/瓷砖地板/会展服务；
  标题：集成电路制造/商业地产/电子化学品）。标题版会把常规公告里的“风险”字样算进来，
  样本更大但更杂；官方口径更窄。
- 2026 年公告官方类型全量回填已完成（2026-11-30），进度文件
  `~/.jujin-agent/outputs/event-backfill.json` 记录 328/328 天、完成。
- `NewsCache`/`AnnouncementsCache` 改批量 upsert（单票 10 条新闻一条 SQL），
  公告 2.2 万条回填约 6 分钟。
- 数据位置：当时公开市场数据是 **SQLite + JSONL**（`quote.db` 的 `bars`/`daily_universe`、
  `reference.db` 的 `valuation`、`market/stock_info.jsonl`、`outputs/batch/*/scores.jsonl`）；
  该状态已被后续 cloud 迁移取代，local 仍保留 SQLite + JSONL，见下一条。
- **已完成（cloud，2026-12-05/06）**：BFF + agent 的 cloud 版公开市场数据已同步到 PG：
  - 行情：`quote.db` 的 `bars`、`daily_universe`（含 ST/可交易/流动性标记）；
  - 估值与资金面：`reference.db` 的 `valuation`、`fundflow`、`margin`、`consensus`；
  - 事件：`reference.db` 的 `news`、`announcements`；
  - 分类：`market/stock_info.jsonl`、`market/stocks.jsonl`（或同步为 PG 表）；
  - 评分：`outputs/batch/{date}/scores.jsonl`。
  - 读端口（`MarketSnapshotPort`/`SectorPerfPort`/`MarketCapPort`/`StockClassificationPort`/
    `ValuationSnapshotPort`）保持不变，换 PG 实现即可；需要迁移任务、增量同步与一致性校验。
    完成前 cloud 必须能读到同一份公开数据根，否则板块/归因/估值工具会明确报
    “快照不足/分类为空/无评分/无估值”，不会静默返回空结果。
- 顺序约定：先把 local 版 agent 补完整，再做 cloud 版兼容。


## 4.z 工具归并与命名一致性 Phase 1（2026-11-30）

- 事件：`stock_events` + `event_impact` → `stock_event_research(mode=timeline|impact)`；
  `sector_event_impact` + `sector_event_ranking` → `sector_event_research`（传 name=单板块，
  不传=按类别排行）。两者统一 `eventKind`、`classification`（auto/official/title）与 `limit`，
  描述改为“公告官方类型优先、缺失回退标题关键词”。
- 报告：`list_reports` + `read_report` → `read_report`（不传 reportId 列出，传则读正文）；
  参数统一 `maxChars`（保留 `max_chars` 别名）。
- 投喂箱：`list_inbox` + `read_document` → `read_document`（不传 name 列出，传则读正文）。
- 定时任务：`schedule_pause` + `schedule_resume` → `schedule_set_enabled(enabled)`。
- 数据：`data_coverage` + `data_update_status` → `data_status(view=coverage|refresh)`；
  输出前缀保持不变，ActionGrounding 规则同步。
- 回测：`get_backtest_capacity` 并入 `list_strategies` 输出（保留“回测能力边界”段落）。
- 命令：`ledger_backfill` / `refresh_calibration` / `export_accuracy_report` 从 `commands`
  能力移入 `trackrecord`（`TrackRecordAbility` 注入 `CommandBus`）；删除 `CommandAbility`，
  能力 18→17。
- 命名：`stock_event_study` → `aigu_signal_study`，与公告/新闻事件研究区分。
- 参数统一（schema 用 camelCase，旧名保留为兼容别名）：`topN`/`top` → `limit`；
  `as_of` → `date`；`max_age_days` → `maxAgeDays`；`dry_run`/`keep_years` →
  `dryRun`/`keepYears`；`historyDays` → `window`；`get_fund_flow`/`get_margin`
  的 `days` → `recent`（`days` 只保留“自然日”语义）。
- 描述修正：`get_quote` 指向 `get_valuation`；`search_news` 指向
  `stock_event_research`；事件工具改为官方类型优先口径。
- 工具数 82→75；黄金工具顺序、ActionGrounding/ActionRules、文档与测试同步更新。
- 同期清掉两处端口化债务：新增 `FundFlowPort`、`EventCoveragePort`，`NewsPort` 增加
  `queryAll`；`CapitalAbility` 改注入 `FundFlowPort`/`MarginPort`/`ConsensusPort`，
  `EventsAbility` 改注入 `AnnouncementPort`/`NewsPort`/`EventCoveragePort`；
  `scripts/check-packages.sh` 重新通过。
- Phase 2 已做：`get_quote`+`get_watchlist_quotes` → `get_quotes`；`batch_score` 并入
  `screen_stocks(codes=...)`；`industry_valuation` 并入 `sector_overview(view=valuation)`；
  移除旧 `get_sector_heat`。工具 75→71。
- Phase 2 暂缓：`sector_stocks`+`screen_stocks` 未合并（`sector_stocks` 支持无评分列成分，
  合并会让 schema 过大且语义变差）；Phase 3 再统一诊断/回测长任务生命周期。


## 4.aa 工具归并 Phase 2（2026-11-30）

- `get_quote` + `get_watchlist_quotes` → `get_quotes`：单只（code）、批量（codes）、
  自选（都不传）统一入口；批量最多 50、缺失逐只列明，单只保留完整详情。
- `batch_score` → `screen_stocks(codes=...)`：传 codes 时转为批量评分查询，
  用 `strategy`/`sortBy` 指定策略；不传 codes 仍做多条件筛选。
- `industry_valuation` → `sector_overview(view=valuation)`：新增 `SectorValuationView`
  复用估值快照横截面统计（中位/区间/最低最高 PE）。
- 移除 `get_sector_heat`：旧 `SectorHeatService` 快照入口下线，板块强度统一走
  `sector_overview`（自算 daily_universe，口径一致）。
- 工具 75→71；`sector_stocks` 保留（无评分也能列成分，合并会让 `screen_stocks`
  schema 过大且语义混杂，见 Phase 2 暂缓说明）。
- 测试：`MarketAbilityTest` / `MarketP2ToolsTest` / `MarketDataToolsTest` /
  `SelectionAbilityTest` / `ValuationAbilityTest` / `PrefixStabilityTest` /
  `ActionGroundingTest` / `ModuleAssemblyShapeTest` 全绿；装配断言 71 工具。


## 4.ab 长任务生命周期统一（2026-11-30，Phase 3）

- 回测：`get_backtest_result` + `cancel_backtest` → `get_task_status` / `get_task_result` / `cancel_task`；
- 深挖：`run_status` + `run_result` + `run_cancel` → 同一组 `get_task_status` / `get_task_result` / `cancel_task`；
- 统一入口放在 `BacktestAbility`（已持有回测摘要与 JobService），注入 `DiagnosisRunService` + `RunStore`；
  深挖状态措辞复用 `DiagnosisAbility.describe`，全文分页复用 `resultPage`。
- 回测结果仍是单段摘要，`get_task_result` 按 offset/maxChars 分页（上限 8000）；深挖全文仍在对象存储。
- 工具 71→69；能力数保持 17。`DiagnosisAbility` 内旧的 run_* 工具实现已删除，
  状态/结果/取消行为测试迁到统一 `get_task_*`/`cancel_task`；`DiagnosisAbility` 构造参数 4→3（不再持有 RunStore）。
- 黄金工具顺序、ActionGrounding/ActionRules、TUI 渲染、容器接线测试同步更新。
- 未合并 `aigu_signal_study` 与 `stock_event_research`：前者是艾古技术信号后验，后者是公告/新闻事件，
  数据源与输出口径不同，合并只会增加一个 mode 分支而不减少认知负担。


## 4.ac 测试与遗留代码清理（2026-11-30）

- 真实外网测试加 `@Tag("network")`（腾讯前复权、Sina 复权对账），surefire 默认
  `<excludedGroups>network</excludedGroups>`；`mvn verify` 不再因无网环境 HTTP 超时失败。
  需要跑真实外部数据时：
  `mvn test -Dtest.excludedGroups= -Dgroups=network`。
- `DiagnosisAbility` 删掉不再挂工具面的 `run_status/run_result/run_cancel` 实现与
  `RunStore` 依赖；统一任务工具仍在 `BacktestAbility`，行为测试改为直接验证
  `get_task_status/get_task_result/cancel_task`。
- 参数解析收敛到 `abilities.support.ToolArgs`：代码归一、日期、整数/严格整数、
  布尔、object schema 共用一份实现；Events/Selection/Capital/Valuation/Backtest/
  Market/Portfolio 的重复 helper 改为委托，避免六套口径各自漂移。
- 全量 `mvn verify`（无任何 `-Dtest` 排除）通过。


## 4.ad 大文件拆分：事件与选股（2026-11-30）

- `EventsAbility` 1111→405 行：
  - `StockEventResearch`：单票时间线 + 事件后表现；
  - `SectorEventResearch`：单板块汇总 + 按类别板块排行；
  - `EventInputLoader`：公告/新闻读取、去重、官方类型优先的分类口径；
  - `EventText`：HTML 清洗与截断。
- `SelectionAbility` 1808→661 行：`StockScreener` 承接 `screen_stocks` 的条件筛选、
  `codes` 批量评分查询与 `sector_stocks` 成分排序；`SectorOverviewService` 承接板块排行/
  画像/估值分布，`SectorTrendService` 承接逐日序列与同类排名；`SectorMetrics` 统一窗口、
  加权基线、格式化与择时参数。能力只保留工具声明与路由。
- 工具名、schema、输出口径不变；`SelectionAbilityTest`、`EventsAbilityTest`、
  `PrefixStabilityTest`、`ModuleAssemblyShapeTest` 全绿。
- 全量 `mvn verify`（无排除）通过。


## 4.ae 回测与长任务拆分（2026-12-01）

- `BacktestAbility` 820→412 行：
  - `AiguSignalStudy`：`aigu_signal_study` 的单票信号扫描与前向统计；
  - `TaskLifecycleService`：`get_task_status` / `get_task_result` / `cancel_task` 的回测与
    full 深挖统一生命周期；
  - `BacktestAbility` 只保留策略列表、提交回测、结果格式化与能力边界。
- 工具名、schema、输出口径不变；`RunBacktestTest`、`CancelBacktestTest`、`TaskToolsTest`、
  `StockEventStudyToolTest`、`PrefixStabilityTest`、`ModuleAssemblyShapeTest` 全绿。
- 全量 `mvn verify`（无排除）通过。

## 4.af engine 测试归位与覆盖率门恢复（2026-12-05）

- 测试宿主从 `local-app` 拆回 engine：assess 77、content 16、quant 37、abilities 22、
  judgment 5、harness 38、web 6、app/watch 8。
- `local-app` 仅保留需要 SQLite/本地 adapter 的集成测试（web 33、abilities 18、app 13、
  scheduler 9、content 7、quant 4、analysis 6、ledger/command 等）。
- 各处补 JUnit / engine-object 测试依赖；harness 评测语料随测试迁入。
- 覆盖率门改为优先读取各模块自己的 JaCoCo 报告；只有 `engine-quant` 允许用
  `local-app` aggregate 补充仍留在本地的数据库集成覆盖。
- 验证：`mvn -Pcoverage -DskipFrontend=true verify`、`scripts/check-coverage.py`、
  `mvn -f jujin-engine/pom.xml test` 均通过。

## 4.ag engine 独立单测补齐（2026-12-05）

- `engine-memory`：5 个 memory 测试从 local-storage 迁回，覆盖率 91.3%。
- `engine-account`：新增 AlertService/AlertJson/WatchlistDefaults 单测，
  覆盖率 50%；顺手修复 AlertJson 旧版裸数组被解析为空的问题。
- `engine-ledger`：新增 AttributionDb 归一/时间兼容/失效条件/分桶单测，
  覆盖率 7.6%（其余为需要账户库的 SQL 表）。
- `engine-market`：新增代码归一、路由策略、错误脱敏、DataSpec、巨潮分类、
  DataSession、TopicCache、TopicNormalizer 单测，覆盖率 10%。
- `engine-web`：新增 LlmGate/AnalysisLimits 单测与全部 DTO 序列化冒烟，
  覆盖率 19.4% → 30.4%。

## 4.ah ledger 数据库 fake 与 market HTTP stub（2026-12-05）

- `engine-ledger`：新增临时 SQLite 账户库 fake（实现 `AccountDatabasePort`，建
  五张账本表），覆盖 decision 写入/批量/回填、node 最慢与聚合、role 待判/统计、
  失效计数、Playbook 生命周期；覆盖率 7.6% → 81.3%。
- `engine-market`：新增本机 HttpServer/HttpGateway stub，覆盖 Webhook 发送、
  TickerResolver、东财 403/500 重试、两融/估值/资金流、巨潮公告/新闻/财务解析；
  覆盖率 10% → 34.4%。
- 顺手修复中文名被当作 6 位代码、以及真实腾讯 K 线测试未打 `network` 标签的问题。
- 验证：全量 `mvn -Pcoverage verify`、`scripts/check-coverage.py`、
  `mvn -f jujin-engine/pom.xml test` 均通过。

## 4.ai SessionQuestionHandlers 端点测试（2026-12-05）

- 用真实临时 `SessionStore` + `PendingQuestions` 构造事件流，覆盖问题列表/回答/撤回。
- 覆盖 pending 过滤、非法 status、缺会话、重复回答、已撤回、已回答撤回冲突。
- `engine-web` 行覆盖率 30.4% → 35.5%。

## 4.aj SessionQueueHandlers 队列端点测试（2026-12-05）

- 用真实 `SessionStore`/`TurnRunner`/`AsyncTurns` 构造 `TurnFactory`，不启动真实轮次。
- 覆盖 interrupt/continue 202、暂停状态、缺会话 400、空/超长补充 400。
- `engine-web` 行覆盖率 35.5% → 37.9%。

## 4.ak 会话生命周期端点测试（2026-12-05）

- `SessionRewindRoutesTest` 从 local-app 迁回 engine-web，用 `AccountDirectoryPort` fake
  替代 local `AccountStore`。
- 覆盖 rewind 成功、目标不存在、排队占用、会话租约冲突。
- 覆盖 status 快照、缺会话 404、会话列表 live/queued/queuePaused 字段。
- `engine-web` 行覆盖率 37.9% → 45.2%。

## 4.al DataFeed/TopicDataResolver 编排测试（2026-12-05）

- 用 `SourceAdapter` fake 覆盖 MERGE 合并、可信度选择、熔断/恢复、skip/asOf。
- 用 fake `TopicCache` 覆盖 session cache、persistent fresh、stale→live 合并、
  历史会话禁止 live fetch、search cache 键/TTL。
- `engine-market` 行覆盖率 34.4% → 51.4%。

## 4.am EventBackfillService 回填测试（2026-12-05）

- 用 HttpGateway stub + fake catalog/write ports 覆盖公告按日期分页、新闻按 limit
  回填、进度文件持久化与重载提示、新闻游标、非法日期区间。
- `engine-market` 行覆盖率 51.4% → 59.0%。

## 4.an ChatHandlers 会话管理测试（2026-12-05）

- 覆盖 history 消息投影、归档默认隐藏、includeArchived。
- 覆盖 clear 归档/重复归档、restore、缺会话 404。
- 覆盖 permanent delete 的 confirm、未归档、成功清理。
- `engine-web` 行覆盖率 45.2% → 52.9%。

## 4.ao ChatStreamHandlers 入口校验测试（2026-12-05）

- 覆盖 message 缺失/空白/超长、账户字段入 body、附件、options 能力开关、
  非法 sessionId、空 JSON body。
- `engine-web` 行覆盖率 52.9% → 54.9%。

## 4.ap 审批待办与逐项决策测试（2026-12-05）

- 覆盖 PendingApprovals 的 pending=false/true、批次快照。
- 覆盖 decide 的缺字段、未知批次、部分决策、completed=false、冲突决策。
- `engine-web` 行覆盖率 54.9% → 57.6%。

## 4.aq 账单查询与诊断缓存辅助测试（2026-12-05）

- AgentBillingHandlers：按 turnId 命中、缺参、缺会话、账单未落盘。
- DiagnoseCnHandlers：缓存完整性判定、result 事件默认字段。
- `engine-web` 行覆盖率 57.6% → 59.6%。

## 4.ar LLM 门控与事件流入口测试（2026-12-05）

- LlmGateFilter：非 LLM 路径放行、账户 key 放行、无 key 503。
- SessionLifecycleHandlers.Events：缺会话 id、非法 after、会话不存在 400。
- `engine-web` 行覆盖率 59.6% → 61.4%。

## 4.as SSE 广播与事件序列化测试（2026-12-05）

- SseBroadcaster：注册/广播/注销/关闭/空客户端。
- AnalysisSerialization：eventMap extra 有无、URL decode。
- `engine-web` 行覆盖率 61.4% → 63.7%。

## 4.at 诊断报告落盘测试（2026-12-05）

- persistReport 写 HTML，latestReport 按市场/代码/时间找最新报告。
- `engine-web` 行覆盖率 63.7% → 64.8%。

## 4.au 会话事件流回放测试（2026-12-05）

- 真实 SseEmitter + 临时 SessionStore 验证历史事件回放与关闭退出。
- `engine-web` 行覆盖率 64.8% → 64.9%。

## 4.av BFF 登录、refresh token 与钱包/账单模型（2026-12-05）

- 登录按用户名限流；新增 `/bff/v1/auth/login|refresh|logout|me`。
- 用户密码 PBKDF2；refresh token 只落 SHA-256 哈希，轮换后旧 token 失效。
- 新增 BffWallet/BffWalletStore、BffBill/BffBillStore 与只读
  `/bff/v1/wallet`、`/wallet/transactions`、`/bills`。
- 外部 OpenAPI、README、部署配置同步；公开充值/支付尚未实现。

## 4.aw BFF turn_bill 接入与钱包扣费/对账（2026-12-05）

- SSE `turn_end` 触发 BFF 拉取 Cloud `turn_bill`，创建 BFF 账单并按 turn 级
  reference 幂等扣钱包。
- `GET /bff/v1/billing/turns/...` 的 200/404 也会落账单；404 记 PENDING。
- `POST /bff/v1/billing/reconcile` 重试 PENDING；余额不足保留 PENDING，充值后可重试。
- 新增 BffBillingClient/Service、SSE tap 与集成测试。

## 4.ax BFF 公开充值订单与退款（2026-12-05）

- BFF 明确为 API-only：只提供 JSON/SSE/API 回调，不提供操作 UI 或静态页面。
- 新增充值订单模型/存储与 `GET/POST /bff/v1/wallet/topups`；创建订单为 PENDING，
  需支付机构通过 `POST /bff/v1/payments/callback` 的 HMAC 验签回调推进 PAID。
- 新增 `POST /bff/v1/bills/{billId}/refund`：仅已结算账单可退，钱包按 bill 级
  reference 幂等入账。
- 新增 Topup/Refund/TopupStore/TopupService/Signature 与集成测试。

## 4.ay BFF 对账定时任务与失败重试（2026-12-05）

- BFF 启动后按 `BFF_RECONCILE_INTERVAL_SECONDS`（默认 60）扫描全部账户到期账单。
- 失败按 30s 指数退避（上限 1h），最多 5 次；到期前不重复请求。
- 账单记录 attempts/nextAttemptAt/lastError；退款按 bill reference 幂等。
- 显式 `POST /bff/v1/billing/reconcile` 保留用于立即重试。

## 4.az 支付回调重放窗口与退款审批（2026-12-05）

- 回调签名改为 `HMAC(timestamp + "\n" + body)`，默认 300s 时间窗；
- 退款默认 24h 窗口；超过自动额度（10 CNY）需要 `X-BFF-Refund-Approval`
  HMAC 审批签名；
- 退款仍按 bill reference 幂等；
- 新增 BffRefundPolicy 与重放/审批/幂等测试。

## 4.ba BFF 存储端口化与 PostgreSQL（2026-12-05）

- 钱包/账单/充值订单抽象为 BffWalletStorePort/BffBillStorePort/BffTopupStorePort，
  file 实现保留，新增 PostgreSQL 实现（行锁、唯一 reference、唯一 turn/key）。
- `BFF_STORAGE=postgres` + `BFF_DB_*` 启用；schema 启动时自动创建。
- 新增 `BffRuntime`，`close()` 统一停止 HTTP、对账调度器和存储；main 注册 shutdown hook。
- 新增 PostgreSQL 集成测试（`BFF_TEST_PG_URL` 环境变量控制）。

## 4.bb BFF refresh token PostgreSQL 与版本化迁移（2026-12-05）

- refresh token 抽象为 `BffRefreshTokenStorePort`，file 实现保留；
  PostgreSQL 实现使用 `DELETE ... RETURNING` 原子轮换。
- BFF 数据库迁移版本化：`bff_schema_version` + V1（钱包/账单/充值）+
  V2（refresh token）；advisory lock 串行化多副本启动。
- `BFF_STORAGE=postgres` 时四类状态全部共享 PostgreSQL。
- 补充 PostgreSQL refresh/迁移测试。

## 4.bc BFF 用户目录迁入 PostgreSQL（2026-12-05）

- 新增 BffUserStorePort；当时保留 file 实现，PostgreSQL 实现使用 bff_user 表；file 实现已在 4.be 删除。
- 迁移 V3 创建 bff_user(user_id, account_id, username unique, password_hash)。
- `BFF_STORAGE=postgres` 时用户、钱包、账单、充值、refresh token 全部共享 PostgreSQL。
- 补充 PostgreSQL 用户认证/查询测试。

## 4.bd BFF 强制 PostgreSQL（2026-12-05）

- 删除 BFF 文件存储运行分支与 file store 实现；`BFF_DB_URL` 必填。
- BFF 用户、钱包、账单、充值、refresh token 全部 Postgres。
- 测试切换到独立 `bff_test` schema；CI 复用 PostgreSQL service，本地通过
  `BFF_TEST_PG_URL`/`JJ_TEST_POSTGRES_URL` 运行。
- `BffRuntime.close()` 统一停止 HTTP、调度器和存储。

## 4.be BFF 强制 PG 与 Cloud 文件对象下线（2026-12-05）

- BFF 删除文件运行分支与 file store 实现；`BFF_DB_URL` 必填，用户/钱包/账单/
  充值/refresh token 全部 PostgreSQL。
- BFF 集成测试改到独立 `bff_test` schema；本地可用 `BFF_TEST_PG_URL`，CI 复用
  `JJ_TEST_POSTGRES_*`。
- Cloud `CloudObjectStorage` 只保留 S3 与 `PostgresObjectStorage`；
  `agent.object.root`/FileObjectStorage 从 cloud 运行时移除。
- 删除 `CloudObjectStorageCapacity` 文件卷容量检查。

## 4.bf Cloud 对象存储边界（2026-12-05）

- `PostgresObjectStorage` 默认单对象 8 MiB 上限，`put/putStream` 超限拒绝；
  V35 将对象内容 TOAST 压缩设为 LZ4。
- 新增 `cloud_object_archive`（V33）与 `CloudObjectRetention`：
  live → archive → 最终删除；默认关闭，按 `agent.object.retention.*` 开启。
- 新增 `CloudObjectArchiver` 每日选主归档/清理。
- 文档：`docs/cloud-object-storage.md`。

## 4.bg 旧文件迁移：N/A（2026-12-05）

- 本机（mac-mini-m6）只读盘点：默认 BFF 数据目录不存在，`/mnt/jujin/objects`
  与 `/data/jujin/objects` 不存在；没有旧 BFF Properties 或旧文件对象。
- 目标部署确认为本机，迁移按 N/A 关闭；未执行任何文件数据导入。
- 一次性盘点、BFF/Cloud 文件导入代码已删除，不在运行时或仓库中长期保留。
- Cloud 对象只保留 PostgreSQL 生命周期能力（大小上限、归档、统计）。

## 4.bi PostgreSQL schema 审计与打磨（2026-12-05）

- Cloud V34：对象表审计列 NOT NULL、删除重复索引、补会话/调度/账户查询索引。
- BFF V4：补钱包流水、账单、充值、refresh token、用户账户索引。
- 保留 BIGINT/TIMESTAMP 混用、无外键等既有设计；原因与后续治理见
  `docs/postgres-schema-audit.md`。
- 新增 Cloud/BFF schema 审计测试；实际库已迁移到 cloud V34 / BFF V4。

## 4.bj 对象存储优化（2026-12-05）

- 单对象默认上限 32 MiB → 8 MiB，符合报告/正文/JSON 场景。
- V35 将 `cloud_object.content` 和归档内容设为 LZ4 TOAST 压缩。
- `CloudStorageStats` 增加 live/archive 实际存储字节、按 contentType 的
  raw/stored/压缩比。
- 回测 `latest-<strategy>.json` 改为 runId 指针，读取时回到完整 `runs/<runId>.json`；
  旧完整 latest 兼容读取。
- 新报告只落 Markdown；HTML 由 `ReportStore.bodyOf` 按需渲染，导出接口仍能拿到
  htmlKey/html 正文。旧报告已存的 HTML 对象继续兼容读取。

## 4.bk BFF token 清理与测试隔离（2026-12-05）

- BFF 新增 `purgeExpired()`；`RefreshTokenCleanupScheduler` 由 BFF maintenance
  scheduler 周期执行，默认 3600 秒，0 关闭；删除过期 token 并记录 WARN。
- BFF 测试使用每 JVM 唯一 schema，测试前清空、JVM 退出删除；`PostgresBffStoreTest`
  不再写 public schema。
- Cloud 测试每次 `configure()` 重建唯一 schema，避免测试、归档和迁移互相污染；
  退出时清理。
- `CloudStorageStats` 的分区统计限定 `current_schema()`。

## 4.bl BFF 多副本登录限流（2026-12-05）

- 新增 `bff_login_rate`（BFF V5）与 `PostgresBffLoginRateLimiter`；
  以规范化用户名 + 分钟窗口做 PG 原子累加，多副本共享同一计数。
- 登录限流不可用时返回 503 `RATE_LIMIT_UNAVAILABLE`，不静默放行。
- 维护任务顺带清理旧窗口；普通请求限流仍是进程内，登录限流不再按副本放大。
- 新增跨实例共享计数测试；BFF 测试表清单加入 `bff_login_rate`。

## 4.bm BFF 迁移资源化（2026-12-05）

- BFF V1–V5 从 `BffPg` 内嵌字符串迁到 `jujin-bff/src/main/resources/db/schema/bff/`；
  `migrations.txt` 显式列出文件，避免 jar 目录枚举不可靠。
- `BffPg` 读取资源、按版本排序、用同一 `bff_schema_version` 账本和 advisory lock 执行。
- SQL 拆分支持单引号、双引号、行注释和块注释中的分号；补迁移资源测试。
- 后续 BFF schema 变更只需新增 `V<n>__name.sql` 并登记到 `migrations.txt`。

## 4.bn Cloud 对象归档运维收口（2026-12-05）

- `CloudObjectArchiver` 记录最近一次 `Report` 与运行时间；每轮日志输出
  archived/purged/oversized，便于确认归档是否真正推进。
- 新增 `CloudObjectArchiverTest`：旧对象归档、未到期 live 不动、lastReport 可观测。
- `docs/cloud-object-storage.md` 增加启用前 dry-run、统计对比和恢复检查步骤。

## 4.bo BFF 维护观测（2026-12-05）

- 新增进程内 `BffMaintenanceStats`：登录限流命中/不可用、refresh token 清理量、
  登录窗口清理量、维护次数/失败数/耗时。
- 维护日志输出结构化 `event=cleanup`，包含 durationMs、清理量和限流计数；
  失败输出 `event=cleanup_failed`。
- 不新增公网 metrics 接口，避免扩大 BFF 外部面；观测走日志，后续需要再接监控采集。

## 4.bp BFF 对账维护观测（2026-12-05）

- `BffMaintenanceStats` 增加对账轮次/耗时、checked/settled/failed/pending 和失败次数。
- 对账日志输出结构化 `event=reconcile`；异常输出 `event=reconcile_failed`。
- 与 token/登录限流清理共用维护调度，便于统一采集。

## 4.bq BFF 迁移 checksum（2026-12-05）

- `bff_schema_version` 增加 `checksum`；已应用迁移首次升级时补齐。
- 启动时校验已应用迁移文件 SHA-256；文件被编辑则拒绝启动，避免只改 SQL 不改版本。
- 新迁移在应用时写入 checksum；补充迁移账本断言。

## 4.br BFF readiness（2026-12-05）

- 新增 `/readyz`，检查 PostgreSQL `SELECT 1`；成功 200，失败 503，不暴露异常细节。
- `/healthz` 保持纯 liveness，避免数据库短暂波动导致容器被反复重启。
- 新增 `PostgresBffReadiness` 与可达/不可达测试；BFF Proxy smoke 同时检查 `/readyz`。

## 4.bs 会话归档观测（2026-12-05）

- `CloudSessionArchiver` 记录 `lastArchived` / `lastRunAt` / `lastError`；
  每轮（即使 0 行）输出完成日志，便于确认选主归档仍在推进。
- 新增 `CloudSessionArchiverTest`：无待归档数据时也能观测到最近运行时间。
- 与对象归档保持相同的运维观测口径。

## 4.bt Cloud 公共数据导入与账本收口（2026-12-05）

- 本机 `quote.db` 已导入 PostgreSQL：`quote.bars` 5755 行、
  `quote.adj_factor` 61 行；`quote.daily_universe` 源表为空。
- 空源表状态从 `FAILED` 改为 `SKIPPED`；只有真正异常才记 `FAILED`。
- V36 给 `cloud_data_version.active_ingest_id` 加外键，并补 ingest 状态索引。
- 新增只读 `CloudDataAuditApp`，按 dataset 查看 active 版本和 ingest 状态分布。
- cloud-core 增加 sqlite-jdbc 运行期依赖，保证一次性 SQLite 导入 CLI 可直接运行。

## 4.bu Cloud 读取闭环（2026-12-05）

- 新增 `CloudDataCoverage`：按 active ingest 统计 quote/fundamental/factor/event/snapshot
  的行数、代码数和最新日期，替换空实现。
- `CloudStockCatalog` 从 active `cloud_bars` 的 distinct code 提供目录；名称暂用代码占位。
- 新增对应用例测试；实际 PG 已有 bars 时，工具不再误报无覆盖。
- 上述缺口已在后续收口：股票名录/分类见 4.bv，reference 全量迁移见 4.bw，
  派生快照见 4.bx，板块性能与派生见 4.ck。

## 4.bv 股票名录/分类入库（2026-12-05）

- 新增 `cloud_stock`（V37）与 `StockJsonlImporter`/`StockJsonlImportApp`：
  stocks.jsonl 与 stock_info.jsonl 按 code 合并，单侧重跑不清空另一侧字段。
- `CloudStockCatalog` 优先读 `cloud_stock`，缺失代码回落到 active bars。
- `CloudStockClassification` 从 cloud_stock 读取 industry/concepts，替换空实现，
  支持行业/概念反向索引、匹配和个股归属。
- 本机 5225 只股票已导入：named=5225、industry=5219、concepts=5223；
  纯数字 area 已在导入时清理；600519 行业源数据为空。

## 4.bw 公共数据全量迁移（2026-12-05）

- 改用 local 实际数据根 `/Users/dzb/Projects/jujin-agent-data/data`，不再使用
  旧发行包稀疏库。
- 从 quote/factor/reference SQLite 快照导入：bars 11,255,427、adj 56,443、
  universe 11,221,814、factor/tech 约 479 万、reference 各表、factor archive
  2015–2024 共 17,836,062 行。
- `cloud_data_version` 全部为 `local-sqlite-full-2026-12-05`（archive 年度版本）；
  旧稀疏 ingest 已清理。
- 清空 public schema 中两份早期测试 `cloud_snapshot`/`cloud_market_context` fixture，
  备份在 `jujin-agent-data/migration-snapshots-20261205/pre-clean-derived.sql`。
- 派生快照/市场上下文仍需预计算重建，不属于源数据迁移。

## 4.bx 派生快照重建（2026-12-05）

- 从 active `cloud_bars` + `cloud_daily_universe` 重建 `cloud_snapshot`：
  11,221,814 行、5,225 个代码、2015-01-05 → 2026-12-04。
- 运行 `MarketContextPrecomputer` 重建 `cloud_market_context`：
  2,912 个交易日、2015-01-05 → 2026-12-04。
- 派生表已不再是测试 fixture；cloud 的 snapshot/context 读取路径有真实数据。
- 快照重建仍以当前 active ingest 为源，后续换数据版本时需要重跑。

## 4.by Cloud 行情刷新闭环（2026-12-05）

- `CloudDataRefresh` 不再空实现：腾讯日线 → `KlineWritePort` → active PostgreSQL bars。
- 支持 `refreshOne`、`refreshAll`、`refreshAllIfStale`，只承诺 CN 日线；
  `sources()` 暴露 `tencent-kline` LIVE 源，写入市场为 CN。
- 实机刷新 600519/600036/600809 各 33 根，latest=2026-12-04；幂等写入 active ingest。
- 新增 `CloudDataRefreshTest`：腾讯响应解析、代码校验、写入端口和 source 台账。
- 其他数据集仍走各自采集链路，刷新失败不会伪装成功。

## 4.bz 行情刷新自动重建派生表（2026-12-05）

- 新增 `CloudDerivedDataRefresher`：行情刷新写入后，按实际 bar 日期区间自动重建
  `cloud_snapshot` 和 `cloud_market_context`。
- 多次刷新按 1.5s 合并为一次，`refreshAll` 不会每只股票重算全表；只处理被刷新
  的日期区间，而不是全历史。
- `MarketContextRebuilder` 提供只重建 market_context 的公开入口，不触发个股因子计算。
- 实机 600519 刷新 33 根后自动重建 snapshot/context 33 个交易日；全量 verify 通过。

## 4.ca 派生数据运维重建命令（2026-12-05）

- 新增 `CloudDerivedRebuildApp`：不刷新行情，单独同步重建指定区间的
  `cloud_snapshot` 与 `cloud_market_context`。
- 使用 `--from YYYY-MM-DD --to YYYY-MM-DD`；重建 snapshot 时按 active bars/universe
  删除并重算该日期区间，context 复用 `MarketContextRebuilder`。
- 实机重建 2026-11-01 → 2026-12-04：snapshot 保持 11,221,814 行，context 重算 25 个交易日。
- 补 `CloudDerivedDataRefresherTest`：指定日期 snapshot 重建成功。

## 4.cb 回测单股序列索引与复权因子缓存（2026-12-05）

- 新增 V38 `idx_cloud_bars_code_series (code, ingest_id, d)`：单股时间序列把
  code / ingest 放在范围列 d 之前，不再依赖把 ingest 放在末尾的主键；
  跨截面查询仍走 `idx_cloud_bars_ingest_cross`。实机索引约 436 MB。
- 根因：主键 `(code, market, period, is_index, d, ingest_id)` 带 active ingest
  过滤时，规划器改走 `(ingest_id, ..., d, code)` 跨截面索引，code 落在范围列之后，
  一次查询退化为数百次索引重启；分区统计信息刷新后仍复现。
- 实机 A/B（600519，2020-01-01 → 2026-12-04，1678 根）：
  - 单条 SQL：28.9 ms → 1.8 ms；
  - 经 `PostgresKlineStore.query`（含 active 版本查询与复权）：10.0 ms → 4.5 ms/次。
- 新增 `AdjFactorPointCache`：按 active ingest 分代缓存单股复权因子点；
  `PostgresKlineStore` 读、`PostgresAdjFactorWriter` 在原地替换后按代码失效，
  避免回测反复取同一股票序列时重复查 `cloud_adj_factor`。
- `PostgresKlineStoreTest` 覆盖因子原地替换、换 ingest 清空缓存和索引存在；
  `AdjFactorPointCacheTest` 覆盖按代码缓存、独立失效和分代清空。

## 4.cc Cloud 市场数据读取适配器（2026-12-05）

- `CloudMarketDataGateway` 不再是空实现：股票身份/名称/行业概念来自 `cloud_stock`，
  K 线走 active bars（CN 前复权，指数走 `queryIndex`），行情走 `CloudLatestQuote`，
  topic 数据经 `TopicDataResolver` 读取持久缓存。
- `getStockInfoStable` 只返回 identity/exchange/board/area，不注入行业与概念，
  保持历史/回测模式的前视防护。
- `CloudLatestQuote` 用 active 日线提供最近收盘行情（`curPrice/lastClose/open/high/low/
  volume/amount/changePct`），并从 `reference.valuation` 补 PE(TTM)/PB/总市值（元→亿元）；
  quote 语义是收盘快照，不是盘中实时价。`latestBatch` 单只失败不影响其它代码。
- `CloudStockCatalog` 现在携带完整 `StockInfo`（名称/地区/行业/概念），
  bars 兜底只取 `is_index=0` 的股票代码，避免指数代码进入股票目录。
- 新增 7 个 PostgreSQL `TopicCache`：K 线、财报、新闻、公告、两融、资金流、行业/概念+估值。
  `TopicDataResolver` 在 cloud 上不再因 `DataFeed` 为空而让七位分析师拿到空数据。
- `CloudBarPartitionManager.ensureYear` 增加事务级 advisory lock：
  两个 Worker 同时首次写入同一年时，`CREATE TABLE IF NOT EXISTS ... PARTITION OF`
  不是并发安全的，会在建分区阶段撞 `relation already exists`。
- 实机（本机 PG）核对 600519/300750：目录名称与行业概念正常；K 线 175 根
  （2026-12-04，前复权）；收盘行情 1513.00 / 205.02；PE/PB/总市值 23.02/6.97/18913.73 亿、
  10.82/2.45/9486.79 亿；KLINE_DAILY/FINANCIALS/NEWS/POLICY/MARGIN/FUND_FLOW/INDUSTRY
  七个 topic 均返回非空内容。
- 新增 `CloudMarketReadTest`：网关、最新行情、目录指数过滤、七个 topic 缓存。

## 4.cd Cloud 报价/持仓/简报读取（2026-12-06）

- `QuoteFetchPort` 从空实现改为 `CloudQuoteFetch`：
  - `fetch(codes, market)` 复用 `CloudLatestQuote`，供自选/持仓批量报价；
  - `fetchBySymbols` 按 `sh000001` 等前缀读 active index bars，返回 code → 收盘报价；
    指数 bars 的 `amt` 是“成交量×价格”推出来的，不填成交额，避免简报显示失真；
  - `fetchDailyVolumes` 读 active 日线，供简报量比。
- `CloudLatestQuote` 对基准指数不填 `amount`；个股仍使用 active bars 的万元口径。
- 报价语义：`LatestQuotePort` 已接腾讯盘中快照（见 4.cm），不可用时回退最近交易日收盘；
  历史 K 线/估值仍读 PostgreSQL，不使用实时价。
- 实机核对：`sh000001`/`sz399001`/`sz399006` 三个指数、600519/300750 个股批量报价、
  600519 近 6 日量能均返回真实数据；`DailyBriefing` 在空自选账户下可正常输出大盘段。

## 4.ce Cloud 盘后采集（2026-12-06）

- `MarketCollectionPort` 不再只在 local 绑定：新增 `CloudMarketCollection`，
  `RuntimeWiring` 注册的 `collect`/`weekly-collect` 在 cloud 上不再因缺绑定记为 FAILED。
- 已接通的步骤：
  - `indexes()`：刷新 000001/000016/000300/000905/000906/399001/399006 日线，
    写 `is_index=1`（000001 同时是平安银行股票代码，指数单独存）；
  - `staleKlines()` / `fullRecollect()`：`CloudDataRefresh` 全市场增量/全量；
  - `margin()` / `valuation()`：东财两融/估值增量写 PostgreSQL。
- `CloudDataRefresh` 改进：
  - 指数刷新按 `sh/sz` 前缀；个股 6→sh、4/8/9→bj、其余→sz；
  - 刷新窗口改为“从 active 最新日期往前 3 天”，不再固定 45 天，停机后能补缺口。
- 板块快照为采集+派生双实现（见 4.ck）；一致预期已接东财 F10 采集（见 4.cl）；
  前复权漂移定向重采已完成评估（见 4.cn / 4.co）：当前因子可沿用，暂不做全量重推；
  `driftedRecollect()` 仍返回 0 并由 `weekly-collect` 全量行情重采兜底。
- 估值首次无数据时只补近 30 日；历史深度由迁移/显式回填负责，避免日任务对
  5000 只股票翻页。
- 实机（本机 PG）：
  - `indexes()` 写入 35 根，`cloud_bars` 指数行保持 31,769（幂等 upsert），
    各指数 max 仍为 2026-12-04；
  - `staleKlines()`（2 只测试代码）写 6 根，600519 max=2026-12-04；
  - 本机到东财 `datacenter-web.eastmoney.com` 连接超时，两融/估值改用假网关 +
    真实 PG 测试 schema 验证：各写入 4 行，latest=2026-12-05。
- 补 `CloudMarketCollectionTest`、`CloudDataRefreshTest` 指数/BJ 前缀用例；
  `CloudEntryWiringTest` 断言 `MarketCollectionPort` 可解析。

## 4.cf Cloud 选股/板块/估值读取（2026-12-06）

- `SectorPerformanceService` 从 local-market 移到 engine-market：它只依赖
  `MarketSnapshotPort`，属于通用计算；cloud 直接绑定为 `SectorPerfPort`，
  不再保留空实现 `CloudSectorPerf`。
- 新增 `CloudSectorRS`：用每日全市场快照聚合成行业日收益，对比 000905 日收益，
  计算“近 10 日平均 RS − 前序平均 RS”，映射到 0–100（50 中性）；
  按 asOf 缓存，供 `ValueStrategy` 的板块相对强弱使用。
- `CloudStockClassification` 增加 code → Entry 的 O(1) 索引，避免
  `profile()/of()` 在 5000 只股票上线性扫描。
- `PostgresValuationStore` 新增：
  - `snapshot(date)`：某日全市场 PE/PB/PS/PCF/总市值横截面；
    请求日无数据回退之前最近一份并带出实际日期；
  - `marketCaps(date)`：同源的 code → 总市值（元）。
  - 两者按 `(requested, ingestId)` 缓存；`append` 后主动失效。
- `CloudMarketModule` 替换原来的空 lambda：
  `SectorRSPort`、`SectorPerfPort`、`MarketCapPort`、`ValuationSnapshotPort`
  全部有真实实现。
- 实机（本机 PG，2026-12-04）：
  - `history(20)` 20 个收益日、5,218 只；`compute(20)` 5,215 只；
  - 市值横截面 5,222 只，600519 总市值 1.891e12 元；
  - 估值横截面 5,222 只，600519 PE(TTM)=23.02；
  - `CloudSectorRS`：600519=43.42、300750=42.58、601198=40.96；
    首次计算 1.65s，后续同日调用 0ms（缓存）。
- 补 `CloudSectorRSTest`（加速行业 >50、无数据中性 50）、
  `CloudMarketReadTest` 估值横截面/市值/回退日期用例；
  `CloudEntryWiringTest` 断言四个端口可解析。

## 4.cg Cloud L0 数据质量与事件覆盖（2026-12-06）

- `DataQualityPort` 从空报告改为 `CloudDataQuality`：与 local `DataL0Check` 同一组规则，
  SQL 换 PostgreSQL，按 active ingest 执行：
  - 行情 OHLC 关系、非正价格/负量、high<low、未来日期、周末行、
    量单位不一致、有量无额；
  - 复权非正因子、同日重复、累计因子倒退；
  - 板块涨跌幅越界；
  - 最新交易日只有指数/非日线、没有个股日线。
- `EventCoveragePort` 从恒 0 改为 `CloudEventCoverage`：白名单
  news/announcements/valuation/margin/fundflow/consensus，
  按 active ingest 统计行数、股票数、日期范围；未登记表名直接拒绝。
- 实机（本机 PG）：
  - L0 全量 11,255,427 根 bars，1.7s，12 项规则全部为 0；
  - news 51,370 行/5,225 只/2026-11-09→11-30；
  - announcements 326,203 行/5,638 只/2026-03-30→11-25；
  - valuation 879,160 行/5,225 只/2026-03-30→12-04；
  - margin 256,409 行/3,726 只/2012-11-02→12-04；
  - fundflow 17 行/7 只；consensus 10,426 行/5,225 只/2026-11-06→12-05。
- 补 `CloudDataQualityTest`：干净数据通过、坏 bar/板块越界被报、事件覆盖与白名单；
  `CloudEntryWiringTest` 断言两个端口可解析。

## 4.ch Cloud 核心客户端 API（2026-12-06）

- 新增 `jujin-engine/engine-app-web`：承载依赖已装配应用服务的共享 HTTP handler。
  `local-web` 只保留本地专属 handler（设置/首启/采集回填/站点/美股港股/回放），
  依赖收缩为真正用到的模块。
- 新增 `CloudClientApiModule`：86 条 `/internal/v1/*` 核心客户端路由，
  与已有 19 条聊天/会话/诊断/账单路由合并为 BFF 的完整 API 面：
  - 行情/搜索/板块分析/行情体检/数据来源；
  - 自选/预警/持仓分析/画像/记忆/报告/账本/复盘/心法/内容索引/能力/角色/命令；
  - 运行状态（诊断长任务）；
  - 会话状态/回放/历史、调度/定时任务、指标、DAG、健康。
- 明确不暴露：回测/量化选股/批量评分/预计算/组合交易、local 设置/首启、数据采集/回填/周期重建、美股/港股、诊断回放、站点管理。
- 新增 `CloudSectorHandlers`（板块趋势/加速度，读 PostgreSQL 板块快照）和
  `CloudDataHandlers`（行情统计/新鲜度）；`PostgresKlineStore` 实现
  `KlineMaintenancePort`，供行情体检使用。
- 实机（本机 PG，真实进程）验证 15 个端点全部 200：
  quote/quotes/kline/search/data freshness+stats/
  reports/schedules/metrics/analysis stats/abilities/dag；
  行情返回 600519 1513.00，搜索返回真实股票，板块返回 derived 快照。
- `CloudEntryWiringTest` 新增客户端 API 冒烟：13 个端点（测试 schema）非 500，并断言回测路由 404；
  所有 handler 在应用启动时即完成依赖解析。
- 更新 `docs/api-contracts.md`、`AGENTS.md` 的 cloud 内部路由口径。

## 4.ci Cloud 新交易日 universe 派生（2026-12-06）

- `CloudDerivedDataRefresher.rebuild` 在重建 snapshot 前调用
  `ensureDailyUniverse(from, to)`：行情刷新只写 `cloud_bars`，snapshot 需要
  `cloud_bars ∩ cloud_daily_universe`，缺 universe 会导致新交易日 snapshot 整日缺失。
- 标记口径：
  - `is_st` / `liquid` 从该股最近一条历史 universe 继承；
  - `tradeable` = 非 ST 且当日成交量 > 0；
  - 新代码无历史时默认 `is_st=0`、`liquid=1`。
- 逐日执行 INSERT：同一条 `INSERT ... SELECT` 看不到本语句刚插入的行，
  连续缺失多个交易日时无法逐日继承 ST/liquid。
- 实机 PG 合成验证（2026-12-08、代码 999999）：
  - 派生 universe `is_st=0 tradeable=1 liquid=1`；
  - snapshot `is_st=false tradeable=true close=10.5`；
  - 验证后已清理 bars/universe/snapshot/market_context 的合成行。
- 补 `CloudDerivedDataRefresherTest.rebuildDerivesMissingUniverseAndCarriesFlags`：
  ST/liquid 跨两个缺失交易日继承，snapshot 同步生成。

## 4.cj Cloud 范围收口：回测/量化只在 local（2026-12-06）

- Cloud API 移除回测/批量评分/预计算/量化选股/策略评分路由；
  `CloudClientApiModule` 从 108 条收缩到 86 条。
- Cloud Runner 只保留 `DiagnosisCloudJobHandler`；
  删除 backtest/batch/precompute 三个 CloudJobHandler。
- Agent 能力：
  - `BacktestAbility` 在 cloud 关闭；
  - `SelectionAbility` 保留板块分析，移除 `aigu_selection` / `screen_stocks`；
  - `PortfolioAbility` 保留持仓分析，移除 `record_trade`。
- 板块分析、持仓分析、诊断/评估都属于内容服务，保留在 cloud。

## 4.ck Cloud 板块采集与派生（2026-12-06）

- 板块采集源码已统一到 `engine-market` 的 `SectorBoardCollector`：东财 push2
  行业/概念 clist，解析后归一成同一套 `SectorEntry`（change_pct 百分比、
  stock_count=涨+跌+平、leader 名称），宿主只绑 `SectorWritePort`。
  采集失败返回 0，不伪装成功。
- 采集连通性实测：东财 push2 行业/概念接口在本机返回
  `HTTP/1.1 header parser received no bytes` / curl `Empty reply from server`；
  当前网络不可用，运行时自动回退到派生。
- 新增通用 `SectorDeriver`：用宿主快照的成分股日收益 +
  `cloud_stock` 行业/概念，等权聚合板块涨跌幅、成分数、领涨股，
  写 `cloud_sector_snapshot`（source=derived，change_pct 为百分比）。
- 派生接入两处：
  - `CloudDerivedDataRefresher.rebuild`：snapshot 重建后、market_context 之前派生；
  - `CloudMarketCollection.sectors()`：先尝试 `SectorBoardCollector.collect(day,200)`，
    无论成败都再派生最近 5 天；采集成功写 eastmoney，失败时派生兜底。
  - local 的 `SectorCollector` 复用同一采集器，只保留熔断和本地派生回退。
- 实机 PG 合成验证（2026-12-08，600519/000858）：
  - 两股行业不同（食品饮料 / 白酒Ⅱ），行业板块各 1 只，按规则跳过；
  - 共有概念 17 个满足 ≥2 成员，写入 17 条；
  - 验证后已清理合成 snapshot 与 sector 行。
- 补 `SectorDeriverTest`：白酒行业 + 消费概念各 2 只，涨跌幅 10%、成分数 2、
  领涨股正确；`SectorBoardCollectorTest`：采集解析、百分比/家数/领涨股归一。

## 4.cl Cloud 一致预期与财报刷新（2026-12-06）

- 一致预期采集已统一到 `engine-market` 的 `ConsensusCollector`：东财 F10
  `ProfitForecast`，按股票写宿主提供的 `ConsensusWritePort`；local/cloud 只绑
  自己的 SQLite/PG 端口。周频由 `weekly-collect` 的 `consensusStale(7)` 触发，
  默认跳过 7 天内已采过的股票。实机该接口可达（600519 返回真实预测）。
- `SignalDataClient` 从 local-market 移到 engine-market，cloud 直接复用；
  cloud/local 不再各写一份解析/采集。
- `FundamentalsRefreshPort` 不再 no-op：`FundamentalsRefresher` 在财报记录
  少于 12 期时按需拉取 `FundamentalsClient`，成功写 `cloud_fundamentals`；
  1 小时冷却，网络失败静默保留已有数据。
- 实机 `datacenter-web.eastmoney.com` 连接超时，财报刷新只完成编译/装配验证，
  未做真实写入；一致预期接口实测可达。

## 4.cm Cloud 盘中报价最小链路（2026-12-06）

- 新增 `CloudLiveQuote`，实现 `LatestQuotePort`：
  - 先用腾讯 `qt.gtimg.cn` 实时报价；
  - 单只/批量失败、停牌或休市时回退 `CloudLatestQuote`（active bars 收盘快照）；
  - 只替换报价读取，K 线/复权/估值/快照仍走 PostgreSQL。
- `LatestQuotePort` 在 cloud 绑定到 `CloudLiveQuote`；自选、持仓、简报、watch 都走同一入口。
- 新增 `watch-quotes` 调度：交易日 9/10/11/13/14/15 点每分钟只跑
  `WatchScanner.scanPriceAlerts()`，公告/资金流/LLM 复核仍由原来的 10 分钟
  `watch` 任务承担。
- 实机（本机网络 + 真实 PG）：
  - 600519 返回 `1513.00 source=tencent`；
  - 批量 600519/000001 返回 `1513.00`/`12.19`，均 source=tencent；
  - 与 active bars 收盘价一致，休市时等价于 EOD。
- 仍是“最小版本”：1 分钟轮询、非逐笔；腾讯不可达时自动退回 EOD，不伪造实时。

## 4.cn 前复权漂移小步方案评估（2026-12-06）

- 可以小步做，但不建议直接全市场重推。建议顺序：
  1. **只检测**：对候选股票拉腾讯 qfq 最近若干日，与 PostgreSQL raw bars
     计算隐含因子，和 `cloud_adj_factor` 比较；只记录候选，不写因子。
  2. **单股重建**：候选股拉完整 qfq + raw 历史，重建因子点，
     经 `AdjFactorWritePort.save()` 全量替换，并失效 `AdjFactorPointCache`。
  3. **定向触发**：先只处理行情刷新中出现大跳空/除权特征的股票，再考虑
     watchlist；仍不跑全市场。
- 风险：因子重推会改变历史前复权 K 线，影响诊断/回测结果，必须带版本、
  可回滚、先 dry-run；因此本轮不实现，只把路径和边界定下来。

## 4.co Cloud qfq 因子评估（2026-12-06）

- 数据规模：active `quote.adj_factor` 56,443 点、5,128 只；日期 1991-02-26 至
  2026-12-11；无 `factor<=0`、无空值、无重复（PK）。
- 与腾讯 qfq 对比：
  - 近 60 日抽样 40 只：调整后收盘与 qfq 最大偏差 0.0000%；
  - 近 300 日抽样 40 只：18 只 >0.1%，5 只 >0.5%，最大 0.9864%（000030），
    无 >1%；差异集中在较早的历史段，属于因子源/历史事件口径差，不影响当前。
  - 97 只无因子，主要是 001/301 新上市股票，尚无除权事件；qfq 也无可用数据。
- 发现并修复一个真实问题：37 只股票的因子文件包含“已公告但尚未到除权日”的
  未来点；`PostgresKlineStore.adjust` 原来用序列最后一点作归一化基准，会把未来
  除权提前折算到当前价，最新偏差最大 3.12%（603101）。改为取最新一根 bar
  当日有效的因子作基准后，37 只全部回到 0%。
- 结论：当前因子整体可用，继续沿用；只保留“未来点不提前生效”的修复。
  若以后需要历史精度（回测/跨年因子），再按 `4.cn` 的定向重建步骤处理历史
  0.1%~1% 的源口径差。

## 4.cp refresh_data 三类刷新接线（2026-12-06）

- `FundamentalsRefreshPort` 增加 `refreshAll(Collection<String>)` 默认方法；
  - local `FundamentalsRefreshService` 覆盖为原有背压批量刷新，返回提交只数；
  - cloud `FundamentalsRefresher` 覆盖为显式逐只拉取并写入，返回成功只数；
  - 0 只时工具返回 FAILED，不把“上游无数据”伪装成成功。
- `DataRefreshService` 新增依赖：`FundamentalsRefreshPort` / `EventBackfillPort` /
  `MarketCollectionPort` / `StockCatalogPort`；保留 2 参构造兼容旧测试。
- 三类行为：
  - `fundamental`：传 codes 只刷这些；不传走股票目录全市场；全市场很慢。
  - `event`：按日期全市场后台回填，不支持 codes；`maxAgeDays` 作为回看天数，
    默认 7；返回进度而不是假装同步完成。
  - `snapshot`：全市场跑 `sectors()`/`margin()`/`valuation()`，不支持 codes；
    分别报告条数，单个失败不掩盖其它结果。
- 测试：新增 `DataRefreshServiceKindsTest` 覆盖 codes/全市场、event 后台启动、
  snapshot 三类计数与 codes 拒绝。
- 工作量评估：**小到中，约 0.5~1 个工作日**；核心是端口批量方法、两个实现和
  `DataRefreshService` 分支，采集器本身已有，不需要新建网络客户端。
- 实机限制与备用源：本机 `datacenter-web.eastmoney.com` 443 超时，但
  `quotes.sina.cn` 可达；`FundamentalsClient` 已加新浪财务 JSON 回退（见 4.cq）。
  事件/快照依赖对应采集链路，工具返回真实 0 行/后台进度，不伪造成功。

## 4.cq 财报备用源：新浪财务 JSON（2026-12-06）

- `FundamentalsClient` 的主机改为可达的 `https://datacenter.eastmoney.com`；
  `datacenter-web` 在部分出口会 443 超时，不再作为默认。
- CN 路径：东财 `RPT_LICO_FN_CPD` 优先，不可达或空结果时回退新浪：
  `https://quotes.sina.cn/cn/api/openapi.php/CompanyFinanceService.getFinanceReport2022`
  （`paperCode=sh600519`、`num=100`，免 token）。
- 字段归一：
  - 营收 `BIZTOTINCO`、归母净利 `PARENETP`、营收同比 `TAGRT`、净利同比 `NPGRT`；
  - 毛利率 `SGPMARGIN`、净利率 `SNPMARGINCONMS`、ROE `ROEWEIGHTED`、
    ROA `ROA`、EPS `EPSBASIC`、BPS `NAPS`；
  - 资产负债率 `ASSLIABRT`、流动比率 `CURRENTRT`、每股经营现金流 `OPNCFPS`；
  - 公告日取 `report_list[*].publish_date`；`20260930` 统一转 `2026-09-30`。
- 实机验证（mac-mini，真实网络，datacenter.eastmoney.com）：
  - CN 600519：104 期，约 0.6s；
  - HK 00700：97 期，归母净利用 `HOLDER_PROFIT` 回退，约 0.15s；
  - US AAPL：186 期，约 0.2s；
  - 东财不可达时 CN 才走新浪；US/HK 直接使用 datacenter 主机。
- 补 `FundamentalsClientTest.parseSina...`、`parseGmainFallsBackToHolderProfitForHk`。
- 备用源边界：新浪仍只覆盖 CN；`totalAssets` 目前不影响因子（因子只检查
  `totalEquity`），新浪用净资产补 `totalEquity`。

## 4.cr 数据源采集收口到 engine-market（2026-12-06）

- 删除两份宿主实现：
  - `local-market` 的 `ConsensusCollector`；
  - `cloud-core` 的 `CloudConsensusCollector` / `CloudSectorCollector`。
- `engine-market` 新增：
  - `collect/ConsensusCollector`：依赖 `SignalDataClient`、`StockCatalogPort`、
    `ConsensusPort`、`ConsensusWritePort`；
  - `collect/SectorBoardCollector`：依赖 `EastMoneyRateLimiter`、`SectorWritePort`。
- local/cloud 只负责绑定写端口、调度、熔断/派生回退；`CloudMarketCollection`
  和 local `SectorCollector` 都复用 `SectorBoardCollector`。
- 测试迁移到 engine-market：`ConsensusCollectorTest`、`SectorBoardCollectorTest`。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m31s）。

## 4.cs 通用刷新器与板块派生收口（2026-12-06）

- `FundamentalsRefresher` 从 cloud 移到 `engine-market/service`：
  - 依赖 `FundamentalsClient` + `FundamentalStorePort`；
  - 提供 `ensureFresh`、`refresh`、`refreshAll`，返回 WRITTEN/EMPTY/FAILED；
  - local `FundamentalsRefreshService` 复用它，只保留并发/背压/统计；
  - cloud 直接绑定它，删除 `CloudFundamentalsRefresh`。
- `SectorDeriver` 从 cloud 移到 `engine-market/derive`：
  - 依赖 `MarketSnapshotPort` + 新增的 `StockProfilePort` + `SectorWritePort`；
  - cloud `CloudStockClassification` 实现 `StockProfilePort`；
  - 删除 `CloudSectorDeriver` / `CloudSectorDerivePort`，cloud 只绑定通用实现。
- local `SectorDerivedService` 保留：它基于本地自选/K 线，和快照派生的输入不同，
  不是重复实现。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m42s）。

## 4.ct P3 评估：漂移重推与逐笔行情（2026-12-06）

- 前复权漂移定向重推：未实施。需要 qfq 全历史 + raw bars 对照后全量替换
  `cloud_adj_factor`，会改变历史前复权 K 线；当前 `4.co` 评估显示近期因子与
  qfq 一致，先不改历史数据。下一步应先做 dry-run 候选检测，再接单股重建。
- 逐笔行情：腾讯 `qt.gtimg.cn` 是快照/报价接口，不是逐笔成交流；当前 `watch-quotes`
  1 分钟轮询是可用上限。真逐笔需要新增行情源/推送链路，暂不实现。
- 本次已完成 P1/P2；P3 保持评估结论，不阻塞内容/诊断。

## 4.cu 边界与命名收口第一批（2026-12-06）

- 证据契约从 `engine-ports` 移到 `engine-runtime`：
  - `EvidenceAwareAbility` / `EvidenceGateway` / `EvidenceLedger` / `EvidenceSource`；
  - `engine-ports` 不再依赖 `engine-runtime`，纯端口层只保留 model/config 依赖；
  - `check-packages` 的端口守卫改为只禁止实现包，允许 `market.model` / `market.port` 契约。
- 市场端口统一到 `engine-ports/market/port`：
  - `LatestQuotePort`、`QuoteFetchPort`、`MarketCollectionPort`、`EventBackfillPort`；
  - `StockCatalogPort`、`SectorRSPort`、`FundamentalsRefreshPort`；
  - `MarginWritePort`、`ValuationWritePort`、`MarketDataGateway`。
- `MarginRecord` / `ValuationRecord` 成为唯一记录模型：
  - 删除 `MarginClient.MarginData` / `ValuationClient.Valuation`；
  - 写入端口不再反向依赖 source client 的嵌套 DTO。
- `TencentFqKLineClient` 从 local-market 移到 engine-market，为 P3 漂移重推复用。
- `SectorRS` 统一到 engine-market：
  - 删除 local `SectorRSService` 与 cloud `CloudSectorRS`；
  - local/cloud 均绑定 `SectorPerfPort + StockClassificationPort + KlineReadPort` 的通用实现。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m33s）。
- P1-6 Web split package 已处理：
  - `engine-web` 保持 `com.jujin.agent.web.handler`；
  - `engine-app-web` 独立为 `com.jujin.agent.web.app.handler`；
  - `local-web` 独立为 `com.jujin.agent.web.local.handler`；
  - route 模块/测试改为显式 import，不再依赖同包可见性。
- 第二批：`SinaAdjFactorClient`、`EastMoneyDividendClient`、`InfowayClient`、
  `FuyaoClient`、`TickFlowClient`、`CailianPressClient`、`DabanClient`、
  `HotStocksClient`、`ChannelPolicies` 已从 local-market 移到 engine-market；
  local 只保留 `EastMoneyKLineAmountClient` / `KLineAmountSource` 两个本地量能补充客户端。
- 第二批全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m34s）。
- P1-7 阶段 1 代码骨架已落：
  - `engine-model` 新增 `AssetClass` / `Venue` / `InstrumentId` / `Instrument` /
    `InstrumentKind` / `InstrumentStatus` / `TradingSession` / `BarPeriod` /
    `AdjustmentType` / `RollRule` / `RollSpec` / `PriceType` / `BarSpec` /
    `Bar` / `InstrumentQuote` / `CurvePoint` / `MacroPoint`；
  - `engine-ports` 新增 `InstrumentCatalogPort` / `PriceSeriesPort` /
    `InstrumentQuotePort` / `TradingCalendarPort` / `CurvePort` / `MacroSeriesPort`；
  - 仅骨架与单元测试，不接存储、数据源或现有股票路径；
  - `InstrumentIdTest` / `BarSpecTest` 覆盖 canonical、合约校验和 seriesKey。

- P0-4 实施：源路由命名与边界收口到 `engine-market/source`：
  - `DataFeed` → `MarketDataFeed`；
  - `RouteProfile` → `SourceRouteProfile`；
  - `DataRefreshPort` → `MarketDataRefreshPort`（留在 source 层，因为它暴露
    `MarketDataFeed.SourceInfo` 健康台账，放 engine-ports 会造成端口反向依赖）；
  - `SourceErrorText` 同步移到 source。
- `MarketDataFeed` 仍在 engine-market，不需要再搬模块；local 通过它实现
  `MarketDataRefreshPort`，cloud 通过 `CloudDataRefresh` 实现同一契约。宿主差异
  只剩 adapter 注册/健康路由与写入实现，属于合理边界。

- P1-6 storage.db split package 已处理：
  - engine-ports 的 `storage.db` 端口/数据类拆到 `storage.port`、`storage.contract`；
  - engine-config `LegacyLayoutGuard` → `com.jujin.agent.config`；
  - engine-account 两个 store → `account.store`；
  - engine-ledger `PlaybookStore` → `ledger.store`；
  - `com.jujin.agent.storage.db` 现在只由 local-storage 定义，不再跨模块；
  - `FactorArchiveManifest` / `FactorCompactCodec` 放 `storage.contract`，避免 db ↔ maintenance 包环。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m43s）。
- P1-7 骨架落代码：instrument/series 模型与端口已新增，未接存储/数据源（见 4.cu 上文）。

- P1-6 根 `com.jujin.agent.storage` split package 已处理：
  - engine-config 的 `AtomicFile` / `DataUtils` / `StoragePaths` / `StorageLayout` /
    `TradingCalendar` / `EnvCascade` / `Freshness` / `StoreFormat` 等移到
    `com.jujin.agent.config`；
  - `com.jujin.agent.storage` 根包现在只由 engine-model 定义；
  - `check-deps` 为 config 增加独立模块映射，并补齐 ledger/local-market/local-web/local-app
    的直接 config 依赖。
- P1-6 完成：`storage.db`、`storage` 根包、`web.handler` 三处主要 split package 均已收口。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m36s）。

后续仍保留：
- `engine-assess` / `engine-abilities` 的包级整理已由业务服务下沉与 LLM 拆分覆盖
  （4.cw–4.df）：abilities 按域分包、assess 只留资产分析域，`core` 作为值/契约包
  不再继续拆分；
- `cloud-core` 的包级整理已于 2026-12-07 收口（见 4.dh）。

## 4.cv L0 规则共享（2026-12-06）

- 新增 `engine-ports/storage/port/L0Rule`：
  - 统一 12 条 L0 规则的用户可见名称、分组和描述；
  - 覆盖行情、完整性、复权、板块四组；
  - 名称保持与既有工具输出完全一致，避免下游文案漂移。
- local `DataL0Check` 与 cloud `CloudDataQuality` 改为按共享 `L0Rule` 生成
  violations 键；SQL 仍由各自宿主提供，方言差异不共享。
- 新增 `L0RuleTest`：规则数量、名称唯一性、分组和关键名称。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m28s）。

`P2` 进展：
- `engine-abilities` 业务服务下沉：已于 2026-12-07 收口（4.cw–4.dd）；
- `engine-llm` / `engine-assess` 分离：已于 2026-12-07 收口（4.df）；
- 仍剩：`cloud-core` 包级整理。

## 4.cw 业务服务从 abilities 下沉（2026-12-06）

- 诊断 run/结果服务移到 `engine-assess/assess/run`：
  `DiagnosisRunService`、`DiagnosisReplayRunService`、`DiagnosisSummary`、
  `DiagnosisFullReport`；`DiagnosisAbility` 只保留工具面。
- 记忆业务服务移到 `engine-assess/assess/memory`：
  `MemoryExtractor`、`MemoryReranker`、`EntityLinker`。
- 组合归因计算移到 `engine-quant/quant/portfolio/PortfolioAttributionCalculator`。
- 用户画像模型与存储移到 `engine-account/account/profile`。
- 新增 `RunDescription`，诊断 run 状态文案不再由 abilities 提供；
  `DiagnosisAbility.describe` 保留为兼容委托。
- 依赖调整：engine-assess 增加 engine-memory，engine-account 增加 engine-config。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m33s）。

- P2 第二批下沉：
  - 事件计算/装载/文本移到 `engine-market/derive`，新增
    `EventResearchSource` 作为中性读取面；`EventsAbility.EventSource` 继承它；
  - `SectorAggregator` / `SectorSeriesCalculator` 移到
    `engine-quant/quant/selection`；
  - `LedgerImport` 移到 `engine-judgment/judgment/io`，移除对 assess 的引用；
  - local-web 不再直接依赖 engine-abilities。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m25s）。
- P2 第三批边界纠正：
  - `ToolArgs` 回到 abilities support：它是工具参数解析，不是领域中性 DTO；
  - `SectorMetrics` / `SectorOverviewService` / `SectorTrendService` /
    `StockScreener` / `SectorValuationView` 回到 abilities：它们仍接收
    `Map<String,Object>` 并返回 `ToolResult`，属于工具适配层，不能因为“在算板块”就搬进 quant；
  - 纯计算 `SectorAggregator` / `SectorSeriesCalculator` 保留在
    `quant/selection`；`ScoreSource` / `UniverseSource` 也保留在那里；
  - `DailyBriefing` 移到 `engine-market/service`，属于内容服务，不依赖 ToolResult；
  - `PortfolioRepository` / `FilePortfolioRepository` 暂不搬：它们依赖
    `PortfolioService` 的持仓模型和 `PortfolioCodec`，直接搬会形成新的跨层依赖。
- 全量验证：`mvn -Pcoverage -DskipFrontend=true verify` BUILD SUCCESS（5m36s）。

仍留在 abilities 的类分两类：
- 工具适配/渲染：`SectorMetrics` / `SectorOverviewService` / `SectorTrendService` /
  `StockScreener` / `SectorValuationView` / `DataRefreshService` /
  `Event*Research` / `TaskLifecycleService` / `AigSignalStudy`；
- 组合工具面：`PortfolioAbility`（只保留工具声明与渲染，领域服务已下沉）。

## 4.cx 组合中性模型与领域服务下沉（2026-12-06）

- 组合模型从 `PortfolioService` 内部抽出为顶层类型，统一放在
  `engine-quant/quant/portfolio`：
  `Trade` / `Holding` / `PortfolioState` / `PortfolioSnapshot` /
  `TradeDecision` / `TradeSide` / `TradeIntent`。
- `TradeDecision` 与诊断评级同名（BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL），
  JSON 字段 `decision` 保持原值，旧 `portfolio.json` 与 `cloud_portfolio.payload`
  无需迁移；组合模块不再 import `assess.DiagnosisResult`。
- 新增 `TradeIntent`：诊断结果由调用方（工具/Web 适配层）映射成中性成交意图，
  `PortfolioService.apply(accountId, intent, market)` 承接原 `execute` 的
  买入按现金、卖出按持仓股数的口径。
- 下沉到 `engine-quant/quant/portfolio` 的类：
  `PortfolioService`、`PortfolioPort`、`PortfolioRepository`、`PortfolioCodec`、
  `FilePortfolioRepository`。abilities 只保留 `PortfolioAbility`（工具面）。
- `AnalysisOpsHandlers.PortfolioExecute` 负责 `DiagnosisResult → TradeIntent` 的
  适配；`QuantWiring` 绑定 `PortfolioPort → PortfolioService` 不变。
- `engine-quant` 的包守护登记 `portfolio`（与 `backtest` 同层：复用其
  `FeeModel`，两者不互相引用）；cloud-core 不再需要声明 `engine-abilities`。
- 测试随领域走：`PortfolioServiceTest` / `PortfolioCodecTest` /
  `PortfolioAttributionCalculatorTest` 移到 `engine-quant`；工具测试留在 abilities。

## 4.cy 估值统计去重（2026-12-06）

- 新增 `engine-quant/quant/factor/ValuationStats`：正样本过滤（PE/PB/PS ≤ 0 不参与）、
  中位数、历史分位、min/max 区间；只管数值，不负责格式化。
- `ValuationAbility` 与 `SectorValuationView` 删除各自的一份
  `positive`/`median`（后者还有 `range`），统一调用 `ValuationStats`；
  分位文本与区间文本仍由两个渲染器各自格式化。
- 新增 `ValuationStatsTest`（正样本过滤/奇偶中位/分位边界/区间空样本）。

## 4.cz 板块事件排行统计下沉（2026-12-06）

- 新增 `engine-market/derive/SectorEventRanker`：板块排行只做纯计算——
  行业中性基准（同行业事件 20 日收益的市值/等权平均）、板块内加权聚合
  （均值/胜率/超额/MAE）、`minSamples` 过滤；权重全 0 时回退等权。
- `abilities/events/SectorEventResearch` 删除 `RankEvent` / `RankStats` /
  `rankStats` 与行业中性基准循环，只保留取数、排序与渲染。
- `EventImpactCalculatorTest` 随计算类移到 `engine-market`；
  新增 `SectorEventRankerTest`（等权/市值加权/零权回退/行业中性/minSamples）。
- 口径保持不变：胜率按样本计数、超额/MAE 缺失项不计入对应均值。

## 4.da 组合现价估值下沉（2026-12-06）

- 新增 `engine-quant/quant/portfolio/PortfolioValuation`：
  持仓 + 现价 → 市值/浮盈亏/权重；取不到行情回退成本价并标记 `estimated`，
  汇总 `holdingsValue` / `totalValue`（现金 + 持仓）。
- `PortfolioAbility` 的 `list_holdings` / `portfolio_risk` / `holding_review`
  删除各自的价格回退、`price * shares`、权重与估算清单计算，统一调用
  `PortfolioValuation`；行情获取仍在工具层（返回 null 由估值器兜底）。
- 口径保持：成本价是缺失行情时的兜底；`holding_review` 仍按 `max(cash,0)`
  计算权重与现金占比，`portfolio_risk` 继续由风险服务内部夹取现金。
- 新增 `PortfolioValuationTest`（报价/回退/零值/负现金/权重分母）。

## 4.db 板块基线与排行下沉（2026-12-07）

- 新增 `engine-quant/quant/selection/SectorBaselines`：行业中性基准、
  全市场窗口均值、有效窗口裁剪；`sector_overview` 与 `sector_trend` 共用。
- 新增 `engine-quant/quant/selection/SectorRanking`：全板块聚合与
  `minMembers` 过滤（`0` = 不按成分数过滤），以及目标板块的多窗口同类排名。
- `abilities/selection/SectorMetrics` 只保留参数解析、市值读取与格式化；
  `SectorTrendService` / `SectorOverviewService` 删除各自的“遍历全板块聚合”循环
  与排名计数。
- ST 判定统一为 `SectorAggregator.isSt`，删除 `SectorMetrics.isStName` 与
  `StockScreener.isStName` 两份重复实现。
- `SectorAggregatorTest` 随计算类移到 `engine-quant`；新增
  `SectorBaselinesTest` / `SectorRankingTest`。

## 4.dc 数据刷新编排下沉（2026-12-07）

- 新增 `engine-market/source/MarketDataRefreshService`：quote/fundamental/event/
  snapshot 的刷新编排改为类型化结果（`QuoteRefresh` / `FundamentalRefresh` /
  `EventRefresh` / `SnapshotRefresh`，失败用 `Failure` 枚举 + 上下文），
  不再返回 `ToolResult` 或工具文案。
- 取源语义集中在 market：只允许 LIVE 且声明写该市场的源、quote 的 CN-only
  边界、强制单源的可用/熔断/topic/写库校验都在这里。
- `abilities/support/dataops/DataRefreshService` 收敛为适配层：kind/source 参数
  校验、结果文案、`ToolResult` 组装；因子重算（`FactorPrecomputeService`）仍由它调用。
- 工具文案与状态语义保持不变（含“全部已是最新”“单源不回落”“0 行不是失败”等）。
- `DataRefreshServiceTest` / `DataRefreshServiceKindsTest` 改为构造
  `MarketDataRefreshService`；`DataOpsAbilityTest` 的 Fake 不变。

## 4.dd 一致预期修正计算下沉（2026-12-07）

- 新增 `engine-market/derive/ConsensusRevisionCalculator`：主财年选择
  （最新快照中财年字符串最大）、同财年最早快照基准、EPS 修正率；纯函数。
- `CapitalAbility.get_consensus` 删除整段财年选择/最早快照查找逻辑，
  只保留取数、渲染与 `ToolResult`；修正文案改用 `Revision.present()`。
- 新增 `ConsensusRevisionCalculatorTest`（空快照/单快照/同财年修正/
  多财年取最大/最新财年无基准/EPS 缺失）。

## 4.de 全量构建收尾（2026-12-07）

- 修复 `local-app/pom.xml` 的前端模块路径：项目拆分后前端在仓库根
  `jujin-webui/`，pom 仍指向 `../jujin-webui`（实际落到
  `jujin-local/` 下）。5 处统一改为 `../../jujin-webui`。
- 全量构建改为包含前端：`mvn -Pcoverage verify` **BUILD SUCCESS（5m20s）**；
  前端 `npm install` → 样式检查 → vitest（7 个文件 / 60 项）→ Vite 构建均通过。
- abilities 业务服务下沉的最终边界：
  - 领域计算在 `engine-quant`（估值统计/板块基线/板块排行/组合估值）、
    `engine-market`（事件排行/数据刷新编排/一致预期修正）、
    `engine-assess`（诊断 run/记忆）、`engine-account`（画像）；
  - abilities 只剩工具适配/渲染：参数解析、取数、文案与 `ToolResult`。
- 本轮六项收口：`ValuationStats`、`SectorEventRanker`、`PortfolioValuation`、
  `SectorBaselines`/`SectorRanking`、`MarketDataRefreshService`、
  `ConsensusRevisionCalculator`。

## 4.df LLM 与资产分析师分离（2026-12-07）

- 新增 `jujin-engine/engine-llm`（包 `com.jujin.agent.llm`），承接模型层：
  `LlmClient`/`LlmClientDefault`/`LlmClientRouter`/`LlmHttpTransport`/
  `LlmRequestBuilder`/`LlmResponseParser`/`LlmRetryPolicy`/`LlmHealth`/
  `LlmHealthProbe`/`LlmCredentialSource`/`LlmSettingsSource`/`LlmEndpoint`/
  `LlmTier`/`LlmRawMessage`/`LlmTurnResult`/`LlmApiException`/`LlmRefusalException`/
  `SetupLlmTester`、`LlmUsageTracker`、`ModelVersion`、`LlmAgentModel`、
  `LlmDigestWriter`。
- `engine-assess` 只保留资产分析域：投研编排、analyst/debate/manager/node/render/
  store/profile/contract/flow/assembly/engine/run/memory；新增对 `engine-llm` 依赖。
- 依赖调整：`engine-app` / `engine-abilities` / `engine-web` / `engine-app-web` /
  `local-app` 声明 `engine-llm`；`engine-harness` 与 `cloud-api` 的 test 依赖
  由 `engine-assess` 改为 `engine-llm`，不再为 LLM 类型拖入整个评估模块。
- 守卫更新：`check-deps` 登记 `llm` 模块；`check-packages` ⑬ 的并发等待扫描路径
  改到 `engine-llm`；`deps-packages.txt` 登记 `com.jujin.agent.llm.`。
- 测试随迁：`assess/llm` 18 个测试，加上 `LlmUsageTracker`、`ModelVersion`、
  `LlmAgentModel`、`LlmAgentModelContinuation`、`LiveContinuationSmoke`、
  `StreamingTurn`，共 24 个测试文件移入 `engine-llm`。
- 全量验证：`mvn -Pcoverage verify` BUILD SUCCESS（5m21s，含前端）。

## 4.dg 诊断历史工具（2026-12-07）

- 新增 `get_diagnosis_history`（`abilities/diagnosis/DiagnosisAbility`）：
  只读已保存的诊断评级，不再为“上次怎么看/为什么降级”重跑 `deep_diagnosis`。
- 参数：`code`（可选，空=最近全部）、`style`、`limit`（默认 5，最大 20）、
  `days`（不给 code 时默认 30 天，最大 3650）。
- 输出：日期、代码/名称、评级、置信度/校准/样本、仓位、风格、质量等级、
  降级原因、理由摘要；历史为空明确说明，不当作失败。
- 质量等级：降级优先；有分析师报告时按覆盖率折算（与 `DecisionQuality` 同口径）；
  跨股票索引行没有报告明细时显示 `—`。
- `DiagnosisStore.parseEntry` 补出 `degraded` / `degradedReason`，历史行与云端 payload 通用。
- `ActionRules` 增加“诊断历史结果”证据声明；工具数 69→70，
  `ModuleAssemblyShapeTest` 与 `PrefixStabilityTest` 黄金清单同步更新。
- 测试：`DiagnosisAbilityHistoryTest` 6 项（评级/降级、质量折算、跨股票+风格过滤、
  空历史、未装配、非法 limit）。
- 全量验证：`mvn -Pcoverage verify` BUILD SUCCESS（5m40s，含前端）。

## 4.dh cloud-core 包级整理（2026-12-07）

- 根包只保留组合/启动入口：`CloudModules`、`CloudStartup`。
- 新增 `cloud.module`：`AgentCloudModule`、`CloudMarketModule`；
  `cloud.config`：`CloudPostgresConfig`。
- `cloud.adapter.market`：名录/分类、报价、行情网关、采集、刷新、派生刷新；
  `cloud.adapter.data`：覆盖度/质量/事件覆盖；
  `cloud.adapter.auth`：账户目录、鉴权过滤器、JWT；
  `cloud.adapter.archive`：会话/对象归档；
  `cloud.adapter.cache`：7 个 topic cache。
- 12 个 CLI 导入/运维 `*App` 移到 `cloud.imports`；文档中的
  `-Dexec.mainClass` / `java -cp` 全限定名同步更新。
- `CloudStartup` 改为 public（`imports` 包需要调用 `prepare()`）；其余内部端口
  （如 `CloudDerivedDataRefresherPort`）保持包内可见。
- 测试随包走：`CloudDataRefreshTest` → `adapter.market`，
  `CloudObjectArchiverTest` / `CloudSessionArchiverTest` → `adapter.archive`
  （它们要访问包内方法）。
- 文档口径：4.cu 里“engine-assess / abilities 包级拆分尚未开始”的旧陈述已改为
  “由 4.cw–4.df 覆盖，只剩 cloud-core”。
- 全量验证：`mvn -Pcoverage verify` BUILD SUCCESS（6m01s，含前端）。

## 4.di 前端项目更名（2026-12-07）

- `jujin-agent-frontend` → `jujin-webui`：它是 Web 客户端，不是某个宿主的私有目录，
  也不与 TUI（`jujin-local-cli`）或未来的 App 混名。
- 同步更新：`local-app/pom.xml` 的前端构建/拷贝路径、CI 缓存路径、
  `bin/jujin.sh` 的 dist 探测、`.gitignore`、README/AGENTS 与当前文档。
- `docs/archive/` 与 `docs/archive/audit-2026-11-18.md` 保留旧名，作为历史记录。
- 全量验证：`mvn -Pcoverage verify` BUILD SUCCESS（5m32s，含前端）。

## 5. 归档

- 历史轮次与阶段日志（R66 及更早、S1–S6、M1/M2、A/B/C/D 阶段、账户/云改造、
  工具结果 Phase 1–12 等）：`docs/archive/refactor-state-history.md`。
- 归档文件顶部有按 `##` 分节的索引；查某次改动为什么这么做，先去那里搜关键词。
