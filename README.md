# jujin-agent

A 股 AI 量化 Agent 平台：行情数据采集 → 53 因子 × 5 策略评分 → 回测引擎 → LLM 诊断引擎 → 前端面板。
基于自研 [Freeway](https://github.com/dzb/freeway) 框架（IoC/HTTP/Boot）开发，JDK 25+。

## 模块结构（9 个 Maven 模块）

| 模块 | 职责 |
|---|---|
| `jujin-agent-runtime` | 与框架无关的运行时原语：`RunSink`、上下文压缩（`ContextPolicy`）、`SteerNote`、`ToolPolicy` |
| `jujin-agent-data-storage` | 表结构 / 迁移 / 读写 / 三个根 —— **唯一碰 SQLite 的模块**（包名仍是 `data.*`，边界靠模块依赖 + 脚本） |
| `jujin-agent-data` | 数据域：行情获取与维护（SPI 适配器、直连客户端、衍生计算、采集编排、幂等写入） |
| `jujin-agent-quant` | 回测域：选股 / 评分（五策略 momentum·value·garp·aigu·pullback）、回测引擎 |
| `jujin-agent-assess` | 诊断域：LLM 诊断引擎（40 节点 DAG、7 分析师、多轮辩论、记忆 / 反思、置信度校准） |
| `jujin-agent-abilities` | Agent 能力 / 工具：选股、组合、回测、报告、账本回填 |
| `jujin-agent-harness` | 一轮对话的执行骨架：`TurnRunner`、会话上下文、心跳 |
| `jujin-agent-app` | 应用壳：装配入口 + 统一 HTTP 层（`web/HttpModule`）+ 聊天 / 画像 / 调度 |
| `jujin-agent-cli` | picocli CLI + TUI（纯 JDK HttpClient 访问后端） |

依赖链：`runtime ← data-storage ← data ← quant / assess ← abilities ← harness ← app(umbrella)`；`cli` 只经 HTTP 访问后端。

## 存储

**三个根，按「丢了会不会疼」切分**。完整布局（含每个子目录装什么）见 [`STORAGE.md`](STORAGE.md)，常量以 `StoragePaths` 为准。

| 根 | 位置 | 怎么改 | 可丢？ | 装什么 |
|---|---|---|---|---|
| 私有根 | `~/.jujin-agent` | `JJ_HOME` | **否** | 配置、账户库、会话、日志、产物 |
| 程序根 | jar 所在目录 | **不可配** | 是 | 运行的那份代码 |
| 公开数据根 | `<程序根>/data` | `JJ_DATA` | 是（重采） | 行情、财报、因子、事件、快照 |

公开数据是 **5 个 SQLite 库**：`quote.db`（全历史不复权 K 线 + 复权因子，GB 级）、
`fundamental.db`（季频财报）、`factor.db`（预计算因子与技术指标，十几 GB）、
`event.db`（新闻 / 公告）、`snapshot.db`（估值 / 两融 / 资金流 / 板块快照）。
账户数据独立在私有根：`accounts/<id>/account.db`（决策账本、归因、排期）+ `sessions/<id>/events.jsonl`。

启动第一行日志会把三个根的实际取值打出来，排查路径问题先看它：

```
[layout] home=/Users/me/.jujin-agent (DEFAULT_HOME) app=/opt/jujin-agent data=/opt/jujin-agent/data (APP_DATA)
```

**H2 已退役**，运行期只用 SQLite。旧 H2 库文件（`store/market.db`、`store/fundamentals.db`）
**不搬也不读**：`LayoutMigration` 只在启动日志里 WARN 一句「已被五库布局取代，确认无用后可删除」——
搬过去没有消费者，连「数据根是否已初始化」的判定都不认它们，等于把垃圾换个地方放。
需要把旧库里的数据取出来，用 `jujin-agent-app` 测试作用域里的一次性迁移工具。

## 构建与运行

```bash
mvn -o -DskipFrontend=true verify        # 全量：编译 + 1271 个测试 + 五道架构断言（retired/packages/cycles/deps/unused-deps）
mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp  # 启动后端 :8080
bin/backend.sh {start|stop|restart|status}                                       # 开发模式后台起停
cd jujin-agent-frontend && npm install && npm run dev                           # 前端 :3000
```

LLM 配置（诊断必需）：`LLM_API_KEY`（或 `DEEPSEEK_API_KEY`）+ `LLM_BASE_URL`。完整配置见 `docs/configuration.md`。

## 架构断言（五道守卫）

全部绑在 `mvn verify`，命中即构建失败。**表里"会误报"一列是刻意写出来的**——
一条断言的可信度取决于你知道它什么时候不可信；碰到红先按这列判断，别直接改代码迁就脚本。

| 守卫 | 查什么 | 什么时候会误报 / 漏报 |
|---|---|---|
| `check-retired.sh` | 退场符号黑名单不得复活（如 `ChatAgent`、`IntentClassifier`、`ChatMemory`、旧命名空间 `com.jujin.agent.support.*`）；模块依赖方向（`data-storage` 不得依赖任何上层、`harness` 主源码不得出现 `assess` 全限定名、`app` 不得依赖 `cli`、`abilities`/`harness` 不得依赖 `web`）；回测编排唯一落点；公开库表只许由 `db/schema/*.sql` 建 | 判据是「行首是否为注释」：块注释续行能排除，但**代码行尾的注释**和**字符串字面量里的全限定名**会被算成"还在用" → 误报；反向依赖用前缀匹配（`import com.jujin.agent.<模块>`），将来若出现同前缀的别的包会被误判 |
| `check-deps.sh` | 内部模块之间：pom 声明的 compile / test 依赖 ↔ 主源码 / 测试源码的实际引用，两个方向都查（用了没声明、声明了没用） | 靠 `jujin-agent-<名>` ↔ `com.jujin.agent.<名>` 对应；**共用包名的模块认不出**（`data-storage` 与 `data` 都在 `com.jujin.agent.data.*`，故前者不在 `MODULES` 里，那条边界交给 Maven 的模块环）；反射/字符串取类名 → 漏报 |
| `check-cycles.sh` | 全仓任意两个包不得互相 `import`；父子包（`a` 与 `a.b`）不计 | 只认 `import`，所以**直接用全限定名**（不 import）的互引漏报；嵌套类 `import a.B.C` 会被截成包 `a.B`（幽灵节点），恰好成环时误报；`import static` 不匹配 → 漏报 |
| `check-packages.sh` | `quant` 包依赖是 DAG；`quant`/`assess` 不得直连 `data.db`；`data` 契约面（`port`/`model`/`spi`）不得反向依赖 `db`/`adapter`/`web`；**端口化债务棘轮**（`abilities`/`app` 直连 `data.db` 的文件清单只减不增） | 棘轮按**文件路径**比基线：文件改名或移动会同时报成「新增了直连」❌ 与「债务减少」ℹ️，需同步更新 `scripts/port-debt.txt`；债务减少只提示、不失败 |
| `check-unused-deps.sh` | 外部依赖：pom 里声明了、本模块 main+test 一处代码引用都没有 → 红；**没登记的外部依赖也红** | 反射 / SPI（`META-INF/services`）/ JDBC 驱动这类源码里永远没有 `import` 的库会误报 → 在 `scripts/deps-packages.txt` 标 `runtime`；只提供资源、只做注解处理的包同理 |

## 文档索引

- `AGENTS.md` — 项目工作指南（架构总览、API 端点速查、数据层、诊断引擎、IoC 约定）
- `STORAGE.md` — 存储布局：三个根、五个公开库、私有根目录树
- `scripts/*.sh` — 五道架构断言，各自的查法与误报边界见上文「架构断言」一节
- `scripts/deps-packages.txt` — `check-unused-deps` 的白名单：`<artifactId> <包前缀>`，或 `runtime`。
  加新依赖时补一行前缀；靠 SPI / JDBC 驱动 / 反射按名字找类的库写 `runtime`
  （源码里永远没有 import，写成前缀必误报）。报红时的三种处置见
  `docs/refactor-state.md` 的「白名单怎么维护」
- `docs/refactor-state.md` — 当前架构状态与决策记录（9 模块基线、已清掉的包级环与债务、待办）
- `docs/configuration.md` — 配置参考（LLM / 诊断 / HTTP / 日志 / CLI）；⚠️ §4.2 的数据库段仍是 H2 时代的旧文，存储配置以 `STORAGE.md` 为准
- `docs/architecture-review.md` — 2026-11 架构重构方案（历史：9→5 模块、统一 HTTP 层、H2 两库 —— 此后模块数又回到 9，现状见 `refactor-state.md`）
- `docs/database-roi.md` — H2 三库→两库合并的 ROI 评估（历史文档，H2 已退役）
- `docs/strategy-design.md` — 策略与回测架构
- `DATA_ARCH.md` / `DATA_SPEC.md` — 数据层架构与契约
- `docs/audit-2026-08-25.md` — 2026-08 代码审计快照（⚠️ 基于旧 9 模块架构，问题请对照当前代码核实）
