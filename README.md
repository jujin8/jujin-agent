# jujin-agent

A 股 AI 量化 Agent 平台：行情数据采集 → 53 因子 × 4 策略评分 → 回测引擎 → LLM 诊断引擎 → 前端面板。
基于自研 [Freeway](https://github.com/dzb/freeway) 框架（IoC/HTTP/Boot）开发，JDK 25+。

> 设计取舍：见 [TASTE.md](TASTE.md)（组合优先、少继承、实验不冒充生产）。

## 项目结构（4 个顶层工程 / 37 个 Maven reactor 项目）

| 工程 | 职责 |
|---|---|
| `jujin-engine` | 可嵌入业务核心 library：model/runtime/config/session/effects/indicators/ports/account/ledger/content/market/llm/quant/judgment/assess/harness/memory/abilities/http-support/http-handlers/composition/testkit；诊断（46 节点 DAG、7 分析师），不拥有 HTTP server/TUI/数据库生命周期 |
| `jujin-local` | 独立本地应用：`local-market`（本地采集/cache/wiring）、`local-storage`（底层 SQLite/文件能力）、`local-adapters`（domain-specific 文件端口实现）、`local-http`（完整 local HTTP/API 边界：路由、filter、setup/settings、OpenAPI）、`local-app`（发行入口）、`local-cli`（TUI） |
| `jujin-cloud` | Cloud core/http/runner/ops：`cloud-core`（Postgres/object storage/JWT/market ports/shared composition）、`cloud-http`（`/internal/v1/*` BFF 入口）、`cloud-runner`（durable job lease/handlers/scheduler loop）、`cloud-ops`（离线 SQLite/JSONL 导入与存储运维 CLI） |
| `jujin-bff` | 独立多租户 BFF（一用户一账户）：认证、钱包/账单、限流、SSE 代理；只依赖 contracts/HTTP，不依赖 engine/cloud Java |

`contracts/` 是 BFF 与 Cloud 共用的 OpenAPI 契约源。依赖方向固定为：

```text
jujin-local ─┐
             ├─→ jujin-engine
jujin-cloud ─┘

jujin-bff ── contracts/HTTP ──→ cloud-http
```

## 架构

jujin-agent 是由 4 个顶层工程、37 个 Maven reactor 项目组成的 A 股分析 Agent 平台，同时支持 **cloud 版**（BFF + Agent + PostgreSQL）与 **local 版**（Agent + SQLite）。

### 整体结构图（SVG）

![jujin-agent 整体结构](docs/architecture-overview.svg)

### 工程与依赖关系（Mermaid）

```mermaid
flowchart TB
  N["Nginx<br/>唯一公网入口"] --> B["jujin-bff<br/>认证 · 钱包/账单 · 限流 · SSE 代理"]
  B -->|"BFF_AGENT_URL（私网）"| A["jujin-agent<br/>业务运行时"]
  W["jujin-webui<br/>Vue 3 + TS + Vite"] -.->|"本地 Web 客户端"| A

  subgraph CLOUD["cloud 版 · jujin-cloud"]
    CH["cloud-http<br/>/internal/v1/*"]
    CR["cloud-runner<br/>durable jobs"]
    CC["cloud-core / cloud-ops"]
    CH --> CC
    CR --> CC
  end

  subgraph LOCAL["local 版 · jujin-local"]
    LH["local-http / local-app / local-cli"]
    LA["local-adapters / local-market"]
    LS["local-storage"]
    LH --> LA --> LS
  end

  subgraph ENGINE["jujin-engine · 共享业务核心 / ports / 装配"]
    E1["model / config / runtime / ports"]
    E2["session / content / ledger / account"]
    E3["market / llm"]
    E4["quant / judgment / assess / harness"]
    E5["memory / abilities"]
    E6["http-support → composition → http-handlers"]
    E1 --> E2 --> E3 --> E4 --> E5 --> E6
  end

  A --> CH
  A --> CR
  A --> LH
  CC --> E6
  LH --> E6
  CC --> PG[("PostgreSQL + 对象存储")]
  LS --> SQ[("SQLite + 本地公开数据根")]
  A --> P["LLM Provider<br/>密钥只在 Agent"]
```

**要点**：`jujin-bff` 管外部身份/钱包/账单并把请求代理给 Agent；`jujin-engine` 是两版共用的业务核心与端口层；cloud 版由 `jujin-cloud` 接 PostgreSQL/对象存储，local 版由 `jujin-local` 接 SQLite/本地公开数据根；`jujin-webui` 是 local 版 Web 客户端。部署拓扑固定为 **Nginx → BFF → Agent → Provider**。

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
需要把旧库里的数据取出来，用 `jujin-local/local-app` 测试作用域里的一次性迁移工具。

## 构建与运行

```bash
# 主构建 / CI 使用 Jeno（Freeway 2.0.6 从 https://dzb.github.io/freeway/ 解析，
# 版本由各模块 jeno.toml / jeno.lock 固定）；Maven POM 保留为兼容构建。
bash scripts/install-jeno.sh           # 首次安装/升级 Jeno CLI
bash scripts/lint.sh                   # 仓库级 lint/架构/契约/文档守卫 + 前端检查/构建
bash scripts/build-jeno.sh --test --uber   # 全量构建 + 测试（带 JaCoCo agent）+ 打包
bash scripts/jeno-coverage.sh --skip-tests # 原生 jeno coverage 分模块报告 + aggregate/自定义门禁
# 或一次跑完 lint + 测试 + 覆盖率 + uber：
# bash scripts/build-jeno.sh --lint --test --coverage --uber
# （cloud 测试需要 PostgreSQL；无 PostgreSQL 时只跑不依赖 PG 的模块测试）

# Maven 兼容构建（本地 Maven 仓库需可解析 com.jujin8.freeway:*:2.0.6）
mvn -DskipFrontend=true verify           # 全量：编译 + 测试 + 架构断言（数量见输出）

# 单端口部署：构建并嵌入前端，再由同一个 8080 提供页面 + API
bash scripts/build-jeno.sh --uber
bin/jujin.sh start                     # 默认 http://127.0.0.1:8080

# jujin.sh 的开发构建固定跳过前端；若 target 里没有前端产物，会优先从
# jujin-webui/dist 自动嵌入。两边都没有时启动仍成功，但页面会提示
# "frontend not built"（不会静默白屏）。

# 前端热更新（可选，第二个端口；API 代理到 8080）
cd jujin-webui && npm install && npm run dev   # http://127.0.0.1:3000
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

cloud profile 拆成两个进程角色：`CloudApp` 只做 BFF API 入口，`CloudRunnerApp`
当前承载 durable `diagnosis.full` 队列和用户定时任务。两者使用同一套共享 Postgres 存储：需要 `JJ_CLOUD_POSTGRES_URL`（或
`agent.cloud.postgres.url`）以及部署时提供的 PostgreSQL JDBC 驱动；迁移脚本在
`jujin-cloud/cloud-core/src/main/resources/db/schema/cloud/`，连接池参数见 `CloudDatabase`。

BFF 调用 cloud profile 时使用短时内部 JWT：`JJ_CLOUD_JWT_SECRET` 必须与 BFF 的
`BFF_AGENT_JWT_SECRET` 一致，`JJ_CLOUD_JWT_AUDIENCE` 默认为 `jujin-agent`，
`JJ_CLOUD_JWT_ISSUER` 与 BFF 的 `BFF_AGENT_JWT_ISSUER` 对齐；账户只从 token 的
`account_id` 解析，不读请求 body/header。

cloud profile 与其他 profile 一样，在 Agent 侧配置 `LLM_API_KEY` 与
`LLM_BASE_URL`。provider key 不再经过 BFF/Gateway；
Agent 自己调用上游、采集 usage、计价并生成账单。

cloud 部署拓扑固定为 **Nginx → BFF → Cloud HTTP**；Cloud Runner 不接收 BFF 流量：
```text
Nginx（入口/负载均衡）
  └─ BFF（身份/账户/钱包，BFF_AGENT_URL 固定 Agent 地址）
       └─ Cloud HTTP（内部 JWT + SSE + 执行/计价）
            └─ PostgreSQL / Object Storage
       └─ Cloud Runner（当前 durable diagnosis.full + 定时任务；结果走共享存储）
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
├── bin/    # jujin-agent.jar、jujin-local-cli.jar、启停/TUI 脚本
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

全部绑在 verify（Jeno 主路径：`bash scripts/lint.sh`；Maven 兼容路径：`mvn verify`），命中即构建失败：

| 守卫 | 一句话 |
|---|---|
| `check-retired.sh` | 退场符号不得复活 + 模块依赖方向（含 `judgment` 只认端口与账本） + 表结构唯一来源 |
| `check-deps.sh` | 动态扫描全部 POM，按精确 FQN 校验内部依赖、scope 与死依赖 |
| `check-cycles.sh` | 包级不得互相 `import` |
| `check-packages.sh` | quant 包依赖 DAG + 契约面方向 + 端口化债务零容忍 + 长活唯一落点 + 提示词唯一装配点 + 图机不认节点 + 业务日期只来自注入时钟 |
| `check-unused-deps.sh` | 外部依赖声明了却不用（含未登记） |
| `check-contracts.py` | local/cloud/external OpenAPI 与真实 Route/BffRoutes 对齐 |

质量门（非架构断言，Jeno 与 Maven verify 都会执行）：

| 守卫 | 一句话 |
|---|---|
| `check-format.py` | 行尾空白 / EOF 换行 / Java 制表符 |
| `check-pom-versions.py` | 模块 pom 不得出现第三方字面版本 |
| `check-docs.py` | README/AGENTS 的顶层工程数、reactor 项目数、DAG、路由、分析师数必须与代码一致 |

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
- `docs/risk-register.md` — 剩余风险清单、已有防护与下一步触发条件
- `docs/cross-project-agent-mechanism-review.md` — Cindy / SolonCode / Solon-AI 机制审视与优先级（研究，未排期）
- `deploy/nginx/README.md` — Nginx SSE 入口配置与验证
- `AGENTS.md` — 项目工作指南（架构总览、API 端点速查、数据层、诊断引擎、IoC 约定）
- `STORAGE.md` — 存储布局：三个根、四库布局（account + quote + reference + factor）、私有根目录树
- `scripts/*.sh` / `check-deps.py` / `check-contracts.py` — 架构与契约守卫；另有质量门 `check-format.py` / `check-pom-versions.py` / `check-docs.py`。查法与误报边界见 `docs/refactor-state.md` 的「五道守卫」
- `scripts/export-session-fixture.py` — 把真实会话导出成上下文压缩评测的 fixture（脱敏 + 自动挑事实候选）
- `tools/llm-stub/LlmStub.java` — **可预期的模型端桩**：按剧本让某个角色拒答 / 429 / 5xx / 超时 / 慢响应 / 半截 JSON / 空响应 / 传输中断 / 先要工具 / 流式 SSE（`--fail none|429|5xx|timeout|slow|trunc|empty|empty-content|drop|tool-calls|sse`），其余返回合法 JSON。
  用来验证"模型出错时应用怎么表现"（重试次数、错误措辞、质量门、完整性摘要、缓存行为）。
  `java tools/llm-stub/LlmStub.java` → 应用设 `LLM_BASE_URL=http://127.0.0.1:9099/v1`；
  每次请求记一行到 `/tmp/llm-stub-calls.log`
- `scripts/deps-packages.txt` — `check-unused-deps` 的白名单：`<artifactId> <包前缀>`，或 `runtime`。
  加新依赖时补一行前缀；靠 SPI / JDBC 驱动 / 反射按名字找类的库写 `runtime`
  （源码里永远没有 import，写成前缀必误报）。报红时的三种处置见
  `docs/refactor-state.md` 的「白名单怎么维护」
- `jujin-webui/src/api/client.ts` — 前端唯一请求出口（base URL / 错误 envelope / 取消）；裸 `fetch` 由 `scripts/check-api-fetch.mjs` 在构建期拦截
- `jujin-webui/src/api/generated.ts` — 由 `npm run gen:api` 从 `docs/openapi.json` 生成的响应类型；`npm run check:api-types` 防契约漂移
- `docs/refactor-state.md` — 当前基线、守卫边界、剩余与必须记住的约束（历史在 `docs/archive/refactor-state-history.md`）
- `docs/configuration.md` — 配置参考（LLM / 诊断 / HTTP / 日志 / TUI）；存储布局以 `STORAGE.md` 为准
- `docs/archive/architecture-review.md` — 2026-11 架构重构方案（历史：9→5 模块、统一 HTTP 层、H2 两库；模块数此后继续变化，现状见 `refactor-state.md`）
- `docs/database-roi.md` — H2 三库→两库合并的 ROI 评估（历史文档，H2 已退役）
- `docs/strategy-design.md` — 策略与回测架构
- `docs/DATA_ARCH.md` / `docs/DATA_SPEC.md` — 数据层架构与契约
- `docs/audit-2026-08-25.md` — 2026-08 代码审计快照（⚠️ 基于旧 9 模块架构，问题请对照当前代码核实）
