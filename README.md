# jujin-agent

A 股 AI 量化 Agent 平台：行情数据采集 → 53 因子 × 4 策略评分 → 回测引擎 → LLM 诊断引擎 → 前端面板。
基于自研 [Freeway](https://github.com/dzb/freeway) 框架（IoC/HTTP/Boot）开发，JDK 25+。

> 设计取舍：见 [TASTE.md](TASTE.md)（组合优先、少继承、实验不冒充生产）。

## 模块结构（17 个 Maven 模块）

| 模块 | 职责 |
|---|---|
| `jujin-agent-runtime` | 与框架无关的循环原语，分五层：`core`（值类型与模型契约）/ `tool`（工具协议）/ `context`（上下文压缩）/ `event`（事件与流解析）/ `loop`（`AgentLoop`） |
| `jujin-agent-effects` | 效果层：审批策略（permissive/readOnly/confirmWrites/unattended）与会话级授权；内核只认 `ToolGate` 端口 |
| `jujin-agent-storage` | 表结构 / 迁移 / 读写 / 三个根 —— **唯一碰 SQLite 的模块**（`com.jujin.agent.storage.*`，不依赖任何内部模块）；`storage.memory` 是**状态归属账本**（每处落盘状态属于哪个作用域） |
| `jujin-agent-indicators` | 技术指标计算（MA/EMA/MACD/RSI/KDJ/BOLL + 技术面摘要）—— 纯计算零 IO，只依赖 storage |
| `jujin-agent-content` | 外部内容与本地文档：抓取（含 SSRF 防护）/ 抽取（HTML、PDF）/ 文档与报告存档 / 本地检索。只依赖 storage |
| `jujin-agent-session` | 会话事件流：seq 续接、三态、按账户分区落盘（只依赖 runtime + storage） |
| `jujin-agent-ledger` | 决策账本与归因（`decision_ledger` / `node_attribution`，账户私有库）—— 回填口径与归因维度是业务规则 |
| `jujin-agent-account` | 账户域：账户身份与切换、自选、告警（`QuoteLookup` 取最新价）。私有根 `accounts/` 下的用户偏好 |
| `jujin-agent-market` | 行情域：数据源 SPI 与适配器、直连客户端、采集编排、衍生计算、缓存与服务（原名 `data`） |
| `jujin-agent-quant` | 回测域：选股 / 评分（四策略 momentum·value·garp·aigu）、回测引擎 |
| `jujin-agent-judgment` | 判断的闭环：到期回填 → 履历统计 → 置信度校准 → 心法沉淀。只认存储端口与账本，不认识分析/工具面/界面 |
| `jujin-agent-assess` | 诊断域：LLM 诊断引擎（46 节点 DAG、7 分析师、多轮辩论、提示词装配、记忆 / 反思） |
| `jujin-agent-abilities` | Agent 能力 / 工具：选股、组合、回测、报告、账本回填、**长期记忆**（`memory_search`/`memory_write`/`memory_forget` + 回合末抽取） |
| `jujin-agent-harness` | 一轮对话的执行骨架：`TurnRunner`、会话上下文、心跳；`prompt`（对话系统提示，静态正文 + 本轮上下文）、`guard`（数字接地校验）、`memory`（回合末沉淀口） |
| `jujin-agent-app` | local 应用壳：共享装配 + 本地账户过滤器 + 统一 HTTP 层（`web/HttpModule`）+ 聊天 / 画像 / 调度 |
| `jujin-agent-cloud` | cloud 入口：内部 JWT 鉴权、Postgres 端口实现（Watchlist/Portfolio/Memory/Session/Account/Profile/Schedule/Diagnosis/Attribution）、连接池与 `db/schema/cloud` 迁移、`/internal/v1/*` 别名 |
| `jujin-agent-cli` | 终端 TUI（纯 JDK HttpClient 访问后端） |

依赖链：`runtime / storage / indicators → session / content / ledger / account → market → quant / assess → abilities → harness → app(umbrella)`；`cli` 只经 HTTP 访问后端。

## 存储

**三个根，按「丢了会不会疼」切分**。完整布局（含每个子目录装什么）见 [`STORAGE.md`](STORAGE.md)，常量以 `StoragePaths` 为准。

| 根 | 位置 | 怎么改 | 可丢？ | 装什么 |
|---|---|---|---|---|
| 私有根 | `~/.jujin-agent` | `JJ_HOME` | **否** | 配置、账户库、会话、日志、产物 |
| 程序根 | jar 所在目录 | **不可配** | 是 | 运行的那份代码 |
| 公开数据根 | `<程序根>/data` | `JJ_DATA` | 是（重采） | 行情、财报、因子、事件、快照 |

公开数据是 **3 个 SQLite 库（四库布局 = +账户库）**：`quote.db`（全历史不复权 K 线 + 复权因子，GB 级）、
`factor.db`（预计算因子与技术指标，十几 GB）、`reference.db`（财报 / 新闻公告 / 估值两融资金流 / 板块快照 ——
原 `fundamental.db`/`event.db`/`snapshot.db` 已合并；旧数据根用 `scripts/migrate-four-db.sh` 在副本上迁移）。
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
# Freeway 2.0.1 正式版在 Maven Central release 仓库；首次构建需联网拉取依赖，
# 缓存齐全后可加 -o。
# 后端-only 迭代（不构建前端）
mvn -DskipFrontend=true verify           # 全量：编译 + 测试 + 五道架构断言（数量见输出）

# 单端口部署：构建并嵌入前端，再由同一个 8080 提供页面 + API
mvn -pl jujin-agent-app -am install -DskipTests
bin/jujin.sh start                     # 默认 http://127.0.0.1:8080

# jujin.sh 的开发构建固定跳过前端；若 target 里没有前端产物，会优先从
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
| 监控 | `http://127.0.0.1:8080/monitor` |
| 设置 | `http://127.0.0.1:8080/settings` |
| API | `http://127.0.0.1:8080/api/...` |
| 健康检查 | `http://127.0.0.1:8080/healthz` |

**深链刷新**：最新 Freeway 2 的 `StaticResourceMount.withSpaFallback(true)` 直接承接 history 路由，
直接打开或刷新 `/monitor`、`/reports` 等地址都会返回前端 `index.html`，由 Vue Router 接管。
`/api/**` 通过一个最具体的无资源 mount 保留 JSON 404；带扩展名的静态资源缺失也不会被 SPA shell 吞掉。
新增前端顶层路由不再需要同步后端白名单，也不需要运行路由同步脚本。

cloud profile 入口（`CloudApp`）使用共享 Postgres 存储：需要 `JJ_CLOUD_POSTGRES_URL`（或
`agent.cloud.postgres.url`）以及部署时提供的 PostgreSQL JDBC 驱动；迁移脚本在
`jujin-agent-cloud/src/main/resources/db/schema/cloud/`，连接池参数见 `CloudDatabase`。

BFF 调用 cloud profile 时使用短时内部 JWT：`JJ_CLOUD_JWT_SECRET` 必须与 BFF 的
`BFF_AGENT_JWT_SECRET` 一致，`JJ_CLOUD_JWT_AUDIENCE` 默认为 `jujin-agent`，
`JJ_CLOUD_JWT_ISSUER` 与 BFF 的 `BFF_AGENT_JWT_ISSUER` 对齐；账户只从 token 的
`account_id` 解析，不读请求 body/header。

cloud profile 与其他 profile 一样，在 Agent 侧配置 `LLM_API_KEY` 与
`LLM_BASE_URL`。provider key 不再经过 BFF/Gateway；
Agent 自己调用上游、采集 usage、计价并生成账单。

cloud 部署拓扑固定为 **Nginx → BFF → Agent**：
```text
Nginx（入口/负载均衡）
  └─ BFF（身份/账户/钱包，BFF_AGENT_URL 固定 Agent 地址）
       └─ Agent（内部 JWT + 执行/计价）
```
Agent 只加载 freeway-cloud 的通用能力，不启用 Fleet 或服务注册中心；
多副本时由 Nginx upstream 静态列 Agent 实例，BFF 侧继续使用固定 `BFF_AGENT_URL`。


LLM 配置（诊断必需）：`LLM_API_KEY` + `LLM_BASE_URL`。完整配置见 `docs/configuration.md`。

## 单机绿色分发包（local_dist）

面向个人设备的免 Maven 包：uber-jar（内嵌前端）+ TUI jar + 启停脚本。

```bash
# 构建（可加 --with-runtime 用 jlink 打包 Java 25 运行时）
scripts/build-local-dist.sh

cd local_dist
./bin/jujin-agent.sh start        # 默认读 config.json，未配置则 8080
# 浏览器打开 http://127.0.0.1:8080/setup 配置模型
./bin/tui.sh                      # 或 TUI：服务没跑会自动启动，输入 /setup
```

安装目录布局（整个 `local_dist` 可原地升级）：

```
local_dist/
├── bin/    # jujin-agent.jar、jujin-agent-cli.jar、启停/TUI 脚本
└── data/   # 公开数据（行情/财报/因子/事件/快照）
```

私有根固定 `~/.jujin-agent`（config/accounts/logs/outputs/runtime，`JJ_HOME` 可覆盖），
不放进 `local_dist`。

打包后一键校验完整闭环（启动 → setup 测连/保存 → 对话 → 工具调用 → 后台回填）：

```bash
cd local_dist
./bin/e2e-check.sh
# 使用已有行情库验证真实回填：
./bin/e2e-check.sh --data ./data
```

- 公开数据根默认 `local_dist/data`；启动器优先用显式 `JJ_DATA`，其次已初始化的
  `<安装目录>/data`，再其次旧包遗留的 `~/.jujin-agent/data`（`JJ_HOME`/`JJ_DATA` 可覆盖）。
- 升级只替换 `bin/`（以及可选 `runtime/`），**不要删除 `data/` 和 `~/.jujin-agent`**。
- `local_dist` 是构建产物，已在 `.gitignore`；不要在源码目录里把它当安装目录改。
- CI 的 `package-local-dist.yml` 在手动触发或推 `v*` tag 时构建、跑 E2E、上传
  `jujin-agent-local-dist-<version>.tar.gz` + SHA256。
- 详细目录/升级说明见 [`docs/deployment.md`](docs/deployment.md)。

## 架构断言与质量门

全部绑在 `mvn verify`，命中即构建失败：

| 守卫 | 一句话 |
|---|---|
| `check-retired.sh` | 退场符号不得复活 + 模块依赖方向（含 `judgment` 只认端口与账本） + 表结构唯一来源 |
| `check-deps.sh` | 内部模块的 pom 声明 ↔ 实际引用（双向） |
| `check-cycles.sh` | 包级不得互相 `import` |
| `check-packages.sh` | quant 包依赖 DAG + 契约面方向 + 端口化债务零容忍 + 长活唯一落点 + 提示词唯一装配点 + 图机不认节点 + 业务日期只来自注入时钟 |
| `check-unused-deps.sh` | 外部依赖声明了却不用（含未登记） |

质量门（非架构断言，同样绑在 `mvn verify`）：

| 守卫 | 一句话 |
|---|---|
| `check-format.py` | 行尾空白 / EOF 换行 / Java 制表符 |
| `check-pom-versions.py` | 模块 pom 不得出现第三方字面版本 |
| `check-docs.py` | README/AGENTS 的模块数、DAG 节点与类型、路由数、分析师数必须与代码一致 |

**各自的误报/漏报边界见 `docs/refactor-state.md` 的「五道守卫」一节；静态断言共同的盲区
（反射、JDBC 驱动、容器装配、配置里的类名）与运行期怎么兜底，见同一文档的
「静态断言管不到的地方」**（都只有一份，这里不重复——两份清单一定会走偏）。

## 文档索引

- `docs/architecture.md` — **目标架构**：App → Nginx → BFF → Agent → Provider；身份、LLM、计费边界
- `docs/bff-agent-chat-contract.md` — BFF → Agent 流式聊天与账单契约（V1）
- `docs/session-fork-rewind-evaluation.md` — 会话 fork/rewind 只读方案评估（P3，暂不排期）
- `docs/session-archive-consistency-audit.md` — 会话删除/归档一致性审计（P4）
- `docs/session-archive-permanent-delete.md` — 会话归档永久删除入口（P6）
- `docs/hitl-pending-resume.md` — HITL 按调用审批、pending 与 resume 闭环
- `docs/cross-project-agent-mechanism-review.md` — Cindy / SolonCode / Solon-AI 机制审视与优先级（研究，未排期）
- `deploy/nginx/README.md` — Nginx SSE 入口配置与验证
- `AGENTS.md` — 项目工作指南（架构总览、API 端点速查、数据层、诊断引擎、IoC 约定）
- `STORAGE.md` — 存储布局：三个根、四库布局（account + quote + reference + factor）、私有根目录树
- `scripts/*.sh` — 五道架构断言；另有质量门 `check-format.py` / `check-pom-versions.py` / `check-docs.py`（文档受控数字）。查法与误报边界见 `docs/refactor-state.md` 的「五道守卫」
- `scripts/export-session-fixture.py` — 把真实会话导出成上下文压缩评测的 fixture（脱敏 + 自动挑事实候选）
- `tools/llm-stub/LlmStub.java` — **可预期的模型端桩**：按剧本让某个角色拒答 / 429 / 5xx / 超时 / 慢响应 / 半截 JSON / 空响应 / 传输中断 / 先要工具 / 流式 SSE（`--fail none|429|5xx|timeout|slow|trunc|empty|empty-content|drop|tool-calls|sse`），其余返回合法 JSON。
  用来验证"模型出错时应用怎么表现"（重试次数、错误措辞、质量门、完整性摘要、缓存行为）。
  `java tools/llm-stub/LlmStub.java` → 应用设 `LLM_BASE_URL=http://127.0.0.1:9099/v1`；
  每次请求记一行到 `/tmp/llm-stub-calls.log`
- `scripts/deps-packages.txt` — `check-unused-deps` 的白名单：`<artifactId> <包前缀>`，或 `runtime`。
  加新依赖时补一行前缀；靠 SPI / JDBC 驱动 / 反射按名字找类的库写 `runtime`
  （源码里永远没有 import，写成前缀必误报）。报红时的三种处置见
  `docs/refactor-state.md` 的「白名单怎么维护」
- `jujin-agent-frontend/src/api/client.ts` — 前端唯一请求出口（base URL / 错误 envelope / 取消）；裸 `fetch` 由 `scripts/check-api-fetch.mjs` 在构建期拦截
- `jujin-agent-frontend/src/api/generated.ts` — 由 `npm run gen:api` 从 `docs/openapi.json` 生成的响应类型；`npm run check:api-types` 防契约漂移
- `docs/refactor-state.md` — 当前基线、守卫边界、剩余与必须记住的约束（历史在 `docs/archive/refactor-state-history.md`）
- `docs/configuration.md` — 配置参考（LLM / 诊断 / HTTP / 日志 / TUI）；⚠️ §4.2 的数据库段仍是 H2 时代的旧文，存储配置以 `STORAGE.md` 为准
- `docs/architecture-review.md` — 2026-11 架构重构方案（历史：9→5 模块、统一 HTTP 层、H2 两库；模块数此后继续变化，现状见 `refactor-state.md`）
- `docs/database-roi.md` — H2 三库→两库合并的 ROI 评估（历史文档，H2 已退役）
- `docs/strategy-design.md` — 策略与回测架构
- `docs/DATA_ARCH.md` / `docs/DATA_SPEC.md` — 数据层架构与契约
- `docs/audit-2026-08-25.md` — 2026-08 代码审计快照（⚠️ 基于旧 9 模块架构，问题请对照当前代码核实）
