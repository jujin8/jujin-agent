# jujin-agent

A 股 AI 量化 Agent 平台：行情数据采集 → 53 因子 × 5 策略评分 → 回测引擎 → LLM 诊断引擎 → 前端面板。
基于自研 [Freeway](https://github.com/dzb/freeway) 框架（IoC/HTTP/Boot）开发，JDK 25+。

## 模块结构（15 个 Maven 模块）

| 模块 | 职责 |
|---|---|
| `jujin-agent-runtime` | 与框架无关的循环原语，分五层：`core`（值类型与模型契约）/ `tool`（工具协议）/ `context`（上下文压缩）/ `event`（事件与流解析）/ `loop`（`AgentLoop`） |
| `jujin-agent-storage` | 表结构 / 迁移 / 读写 / 三个根 —— **唯一碰 SQLite 的模块**（`com.jujin.agent.storage.*`，不依赖任何内部模块）；`storage.memory` 是**状态归属账本**（每处落盘状态属于哪个作用域） |
| `jujin-agent-indicators` | 技术指标计算（MA/EMA/MACD/RSI/KDJ/BOLL + 技术面摘要）—— 纯计算零 IO，只依赖 storage |
| `jujin-agent-content` | 外部内容与本地文档：抓取（含 SSRF 防护）/ 抽取（HTML、PDF）/ 文档与报告存档 / 本地检索。只依赖 storage |
| `jujin-agent-session` | 会话事件流：seq 续接、三态、按账户分区落盘（只依赖 runtime + storage） |
| `jujin-agent-ledger` | 决策账本与归因（`decision_ledger` / `node_attribution`，账户私有库）—— 回填口径与归因维度是业务规则 |
| `jujin-agent-account` | 账户域：账户身份与切换、自选、告警（`QuoteLookup` 取最新价）。私有根 `accounts/` 下的用户偏好 |
| `jujin-agent-market` | 行情域：数据源 SPI 与适配器、直连客户端、采集编排、衍生计算、缓存与服务（原名 `data`） |
| `jujin-agent-quant` | 回测域：选股 / 评分（五策略 momentum·value·garp·aigu·pullback）、回测引擎 |
| `jujin-agent-judgment` | 判断的闭环：到期回填 → 履历统计 → 置信度校准 → 心法沉淀。只认存储端口与账本，不认识分析/工具面/界面 |
| `jujin-agent-assess` | 诊断域：LLM 诊断引擎（40 节点 DAG、7 分析师、多轮辩论、提示词装配、记忆 / 反思） |
| `jujin-agent-abilities` | Agent 能力 / 工具：选股、组合、回测、报告、账本回填、**长期记忆**（`memory_search`/`memory_write`/`memory_forget` + 回合末抽取） |
| `jujin-agent-harness` | 一轮对话的执行骨架：`TurnRunner`、会话上下文、心跳；`prompt`（对话系统提示，静态正文 + 本轮上下文）、`guard`（数字接地校验）、`memory`（回合末沉淀口） |
| `jujin-agent-app` | local 应用壳：共享装配 + 本地账户过滤器 + 统一 HTTP 层（`web/HttpModule`）+ 聊天 / 画像 / 调度 |
| `jujin-agent-cloud` | cloud 入口：内部 JWT 鉴权、Postgres 端口实现（Watchlist/Portfolio/Memory/Session/Account/Profile/Schedule/Diagnosis/Attribution）、连接池与 `db/schema/cloud` 迁移、`/internal/v1/*` 别名 |
| `jujin-agent-cli` | picocli CLI + TUI（纯 JDK HttpClient 访问后端） |

依赖链：`runtime / storage / indicators → session / content / ledger / account → market → quant / assess → abilities → harness → app(umbrella)`；`cli` 只经 HTTP 访问后端。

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
# Freeway 2.0.0-SNAPSHOT 在 Maven Central snapshots 仓库（POM 已声明），
# release 仓库只有正式版。首次构建需联网拉取快照；缓存齐全后可加 -o。
# 后端-only 迭代（不构建前端）
mvn -DskipFrontend=true verify           # 全量：编译 + 1973 个测试 + 六道架构断言

# 单端口部署：构建并嵌入前端，再由同一个 8080 提供页面 + API
mvn -pl jujin-agent-app -am install -DskipTests
bin/backend.sh start                     # 默认 http://127.0.0.1:8080

# backend.sh 的开发构建固定跳过前端；若 target 里没有前端产物，会优先从
# jujin-agent-frontend/dist 自动嵌入。两边都没有时启动仍成功，但页面会提示
# "frontend not built"（不会静默白屏）。

# 前端热更新（可选，第二个端口；API 代理到 8080）
cd jujin-agent-frontend && npm install && npm run dev   # http://127.0.0.1:3000
```

### 单端口访问

默认端口 **8080**（由 `freeway.http.server.port` / `PORT` 决定）。前端构建产物会被嵌入后端，
后端同时提供 SPA 页面与 API；不需要再单独开前端端口。

| 用途 | 地址 |
|---|---|
| 首页 | `http://127.0.0.1:8080/` |
| 准确率报告 | `http://127.0.0.1:8080/reports` |
| 索引修复记录 | `http://127.0.0.1:8080/content-index` |
| 对话 | `http://127.0.0.1:8080/chat` |
| 回测 | `http://127.0.0.1:8080/backtest` |
| 批量评分 | `http://127.0.0.1:8080/batch` |
| 板块 | `http://127.0.0.1:8080/sector` |
| 设置 | `http://127.0.0.1:8080/settings` |
| API | `http://127.0.0.1:8080/api/...` |
| 健康检查 | `http://127.0.0.1:8080/healthz` |

**深链刷新**：后端已为上述 history 路由提供 SPA fallthrough，直接打开或刷新
`/reports` 等地址都会返回前端 `index.html`，由 Vue Router 接管。`/api/**` 未知路由
仍返回 JSON 404，带扩展名的静态资源缺失也不会被 SPA shell 吞掉。

新增前端顶层路由时，需要同步：
`jujin-agent-frontend/src/router/index.ts` 与
`jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java` 的 `PATHS`。

校验脚本：

```bash
bash scripts/check-spa-routes.sh                 # 只检查
bash scripts/check-spa-routes.sh --fix           # 补前端漏掉的路由
bash scripts/check-spa-routes.sh --fix --prune   # 同时删除后端多余路由
```

默认只检查，漏改或多出路由都会非零退出；`--fix` 只补漏掉的路由，
`--prune` 必须与 `--fix` 一起使用，才会删除后端多出的路由（删除前请确认）。
`--prune` 单独使用会直接返回 `2`。检查已绑定在 `mvn verify`。

也可以显式传入两个文件，便于在临时副本上验证脚本本身：

```bash
bash scripts/check-spa-routes.sh [--fix] <router.ts> <SpaFallbackHandler.java>
```

**双向报错示例**

前端新增了路由，但后端漏注册：

```text
❌ 前端顶层路由未注册 SPA fallthrough：
   /sector
   修法：同步 jujin-agent-frontend/src/router/index.ts 与
   jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java
   或运行：bash scripts/check-spa-routes.sh --fix
```

执行 `--fix` 后：

```text
✅ 已补充 1 条 SPA 路由：/sector
✅ 前端顶层路由与 SPA fallthrough 一致（8 条）
```

后端 `PATHS` 多了一条前端已不存在的路由：

```text
❌ SpaFallbackHandler.PATHS 有前端不存在的路由：
   /legacy
   当前 --fix 不会删除多余路由；确认后加 --prune。
   或运行：bash scripts/check-spa-routes.sh --fix --prune
   修法：同步 jujin-agent-frontend/src/router/index.ts 与
   jujin-agent-app/src/main/java/com/jujin/agent/web/handler/SpaFallbackHandler.java
```

执行 `--fix --prune` 后：

```text
✅ 已补充 1 条 SPA 路由：/sector
✅ 已删除 1 条多余 SPA 路由：/legacy
✅ 前端顶层路由与 SPA fallthrough 一致（8 条）
```

也可单独运行行为测试：

```bash
bash scripts/check-spa-routes.test.sh
```

覆盖干净副本、漏路由补缺、多路由不删除、`--fix --prune` 删除、补缺+删除、
`--prune` 单独使用应失败等 6 条用例；该测试也已绑定 `mvn verify`。

默认检查时两种情况都会返回退出码 `1`；`--fix` 补齐缺失路由后返回 `0`。
一致时输出：

```text
✅ 前端顶层路由与 SPA fallthrough 一致（8 条）
```

cloud profile 入口（`CloudApp`）使用共享 Postgres 存储：需要 `JJ_CLOUD_POSTGRES_URL`（或
`agent.cloud.postgres.url`）以及部署时提供的 PostgreSQL JDBC 驱动；迁移脚本在
`jujin-agent-cloud/src/main/resources/db/schema/cloud/`，连接池参数见 `CloudDatabase`。

BFF 调用 cloud profile 时使用短时内部 JWT：`JJ_CLOUD_JWT_SECRET` 必须与 BFF 的
`BFF_AGENT_JWT_SECRET` 一致，`JJ_CLOUD_JWT_AUDIENCE` 默认为 `jujin-agent`，
`JJ_CLOUD_JWT_ISSUER` 与 BFF 的 `BFF_AGENT_JWT_ISSUER` 对齐；账户只从 token 的
`account_id` 解析，不读请求 body/header。

当前代码的 cloud profile LLM 出口可切到 Token Gateway：配置 `JJ_BFF_URL` 与
`JJ_BFF_INTERNAL_KEY`（agent 向 BFF 取短时 gateway token），把 `LLM_BASE_URL`
指向 Gateway；`LLM_API_KEY` 可留空，供应商 key 只放 Gateway。Gateway token
按请求账户缓存并绑定到异步 turn，agent 不持有供应商 key。

> 这是**当前代码**的兼容路径。目标架构已改为 Gateway 不独立、provider key/LLM
> 调用/计价/账单在 Agent，BFF 只保留身份、钱包、支付；迁移完成前上述配置仍有效。
> 见 `docs/architecture.md`。

cloud profile 多副本注册（可选，配置后启用 freeway-cloud）：
```bash
export JJ_CLOUD_REGISTRY_NODES='http://registry-1:8060,http://registry-2:8060'
export JJ_CLOUD_REGISTRY_TOKEN='...'          # 与注册节点一致
export JJ_CLOUD_REGISTRY_SERVICE_ID='jujin-agent-cloud'
```
未配置 nodes 时保持单实例/进程内行为，不加载 FleetRegistryModule。

LLM 配置（诊断必需）：`LLM_API_KEY`（或 `DEEPSEEK_API_KEY`）+ `LLM_BASE_URL`。完整配置见 `docs/configuration.md`。

## 架构断言（六道守卫）

全部绑在 `mvn verify`，命中即构建失败：

| 守卫 | 一句话 |
|---|---|
| `check-retired.sh` | 退场符号不得复活 + 模块依赖方向（含 `judgment` 只认端口与账本） + 表结构唯一来源 |
| `check-deps.sh` | 内部模块的 pom 声明 ↔ 实际引用（双向） |
| `check-cycles.sh` | 包级不得互相 `import` |
| `check-packages.sh` | quant 包依赖 DAG + 契约面方向 + 端口化债务零容忍 + 长活唯一落点 + 提示词唯一装配点 + 图机不认节点 + 业务日期只来自注入时钟 |
| `check-unused-deps.sh` | 外部依赖声明了却不用（含未登记） |
| `check-spa-routes.sh` | 前端顶层路由与 `SpaFallbackHandler.PATHS` 一致（单端口深链）；`--fix` / `--prune` 可自动同步 |

**各自的误报/漏报边界见 `docs/refactor-state.md` 的「五道守卫」一节；静态断言共同的盲区
（反射、JDBC 驱动、容器装配、配置里的类名）与运行期怎么兜底，见同一文档的
「静态断言管不到的地方」**（都只有一份，这里不重复——两份清单一定会走偏）。

## 文档索引

- `docs/architecture.md` — **目标架构**：App → Nginx → BFF → Agent → Provider；身份、LLM、计费边界
- `docs/bff-agent-chat-contract.md` — BFF → Agent 流式聊天与账单契约（V1）
- `docs/infra-assessment.md` — 2026-11-14 基础设施评估快照（含历史架构讨论）
- `AGENTS.md` — 项目工作指南（架构总览、API 端点速查、数据层、诊断引擎、IoC 约定）
- `STORAGE.md` — 存储布局：三个根、五个公开库、私有根目录树
- `scripts/*.sh` — 六道架构断言；查法与误报边界见 `docs/refactor-state.md` 的「五道守卫」
- `scripts/export-session-fixture.py` — 把真实会话导出成上下文压缩评测的 fixture（脱敏 + 自动挑事实候选）
- `tools/llm-stub/LlmStub.java` — **可预期的模型端桩**：按剧本让某个角色拒答 / 429 / 5xx / 超时 / 慢响应 / 半截 JSON / 空响应 / 传输中断 / 先要工具 / 流式 SSE（`--fail none|429|5xx|timeout|slow|trunc|empty|empty-content|drop|tool-calls|sse`），其余返回合法 JSON。
  用来验证"模型出错时应用怎么表现"（重试次数、错误措辞、质量门、完整性摘要、缓存行为）。
  `java tools/llm-stub/LlmStub.java` → 应用设 `LLM_BASE_URL=http://127.0.0.1:9099/v1`；
  每次请求记一行到 `/tmp/llm-stub-calls.log`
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
