# API 契约与 OpenAPI

> 契约从代码生成、可校验、覆盖率只能升。当前包含 local、cloud internal、BFF external 三份契约；历史审计背景见 `docs/archive/audit-2026-11-18.md`。

## 契约文件

```text
contracts/local-app.openapi.json       local /api 生成快照
contracts/cloud-internal.openapi.json  cloud /internal/v1 路由清单（由真实 Route 声明生成）
contracts/external-app.openapi.json    BFF 外部 /bff/v1 契约
```

local：

```text
HttpModule（local API 真实路由表：method/path/handler）
        +
ApiContracts（schema 清单）
        ↓
OpenApiDocument（渲染）
        ↓
docs/openapi.json（生成快照）
        ↓
contracts/local-app.openapi.json（守卫要求与快照一致）
```

- local 路由表在 `jujin-local/local-http/src/main/java/com/jujin/agent/local/http/HttpModule.java`；
  契约清单在 `jujin-local/local-http/src/main/java/com/jujin/agent/local/http/openapi/ApiContracts.java`。
- `OpenApiDocument.java`：生成器；未建模路由自动补通用 JSON 对象并打 `x-unmodeled`。
- `docs/openapi.json`：**生成物**，不要手改；用独立脚本生成并同步契约副本：

  ```bash
  bash scripts/gen-local-openapi.sh
  ```

  脚本会跑 `OpenApiSnapshotTest` 更新 `docs/openapi.json`、复制到
  `contracts/local-app.openapi.json`、有 npm 时重生成前端类型，最后跑契约守卫。

cloud：

```text
CloudClientHttpModule + CloudInternalHttpModule
        ↓ Route.get/post/...
scripts/gen-cloud-contract.py
        ↓
contracts/cloud-internal.openapi.json
```

- Cloud 契约的 path/method 必须来自真实 Route 声明；全部 104 条操作的成功响应均已绑定命名 schema：
  - 与 local 同 handler 的 101 条操作直接复用 `docs/openapi.json` 中对应方法的组件（含请求体/参数/响应），
    组件依赖递归复制到 cloud 契约；`GET /internal/v1/analysis/batch/status` 复用 local POST 的
    `BatchDiagnosisStatus` schema。
  - cloud-only 3 条单独建模：`/metrics/storage`（`StorageStatsView`）、`/chat/stream`（SSE +
    `ChatStreamRequest`）、`/billing/turns/{sessionId}/{turnId}`（`TurnBillView`）。
- `scripts/check-contracts.py` 除 `$ref` 完整性外，禁止成功响应退回裸 `object`。
- 更新 Cloud 路由后运行 `python3 scripts/gen-cloud-contract.py` 并 review diff。

BFF：

- `contracts/external-app.openapi.json` 是外部契约；
- `BffRoutes.DOCUMENTED` 维护 BFF 对外操作清单；
- `scripts/check-contracts.py` 与 `BffContractConformanceTest` 双向校验。

## 覆盖口径

`docs/openapi.json` 根部有 `x-contract-coverage`：

```json
{ "total": 161, "modeled": 152, "unmodeled": 9 }
```

- **modeled**：有命名的 request/response schema（长任务、回测、重放、账本、行情、画像等）。
- **unmodeled**：仍是 `Map` 拼接；文档给出通用 JSON 对象 + `x-unmodeled` 原因。
  这不是"假装定义好"，而是显式待办。
- 非 JSON 路由（SSE/HTML/导出）按真实媒体类型输出（`text/event-stream` / `text/html` /
  `text/csv`），不会套 JSON schema。

覆盖率由 `ApiContractCoverageTest` 钉住：已建模数量下降、契约指向不存在的路由、
`$ref` 悬空都会让构建失败。

## 行情字段单位（自本版起）

- `MarketQuote.volume` / `KlineBar.volume`：**手**
- `MarketQuote.amount` / `KlineBar.amount`：**万元**
- 价格：不复权真实价（读取时按复权因子前复权）

单位已写进对应 schema 的 `description`（`docs/openapi.json` 由代码生成）。
旧 `quote.db` 的成交额由 V101 一次性从元迁移到万元，并写入自证标记
`quote.db.app_meta.amount_unit=wan`；标记缺失或量级不符时启动失败。

数据源台账（`GET /api/data/sources`）的 `DataSourceInfo` 含 `writeBackMarkets`：
该源会真正写入 KlineStore 的市场。本版只承诺 CN（Tencent / TickFlow = `["CN"]`），
Sina/Yahoo 为空数组（只读源，HK/US 写库暂停）。

## 已建模域（151 条）

- 长任务：run 查询/取消、LLM 重放（提交/状态/CSV/取消）、quant 回测（提交/进度/结果/取消）。
- 状态面：批量评分（状态 + 荐股）、预计算、数据回填（含窗口/断点）、周/月线重建。
- 单机首启：`/api/setup/status`（默认零网络，`?probe=1` 才探测）与
  `/api/setup/llm/test`（测试不落库、不返回上游 body）。
- 对话/会话：同步/异步对话、会话列表/状态、审批（待办/决策）、问题（列表/回答/撤回）、消息级回退、对话历史。
- 账本：统计（策略/周期桶 + 置信度校准）、待回填、角色命中率。
- 诊断：完整诊断/最新/历史/趋势/重跑；历史行与分析师报告都有命名 schema。
- 分析读模型：`/api/analysis/latest|history|batch/{market}|batch/status`、US/HK 完整诊断、
   `/api/pm/{style}` —— `web.dto.AnalysisViews` 与 `web.dto.PmViews`。历史行统一走
   `AnalysisViews.historyRow`（索引行里的 `_fingerprint` 与完整结果字段不进列表读模型，
   完整内容走单票诊断）；
- 量化筛选：`/api/batch/scores`、`/api/selection/aigu`、`/api/strategy/score/{code}`、
   `/api/screen`、`/api/sectors/trend|acceleration` —— `web.dto.QuantViews`。
   评分行同时带综合分与 `aiguPattern`/`aiguFail`（分数排名 ≠ 实际可买）；
   `strategy/score` 的 `factors` 与 `factorGroups` 两种视角互斥、另一侧为 null；
- 会话控制：停止/继续/补充（steered/queued/turn/unknown/rejected 五态回执）/
   会话级工具授权/归档/恢复/永久删除 —— `web.dto.SessionViews`。动作端点失败也返回
   **回执**（同一外壳 + 稳定 `code`），不是错误体；
- 配置：站点的列表/保存/删除/试抓（`web.dto.ConfigViews`）、`PUT /api/profile`；
- 内容维护：`GET /api/content-index/repairs`（`web.dto.ContentViews`）；
- 数据回填：`POST /api/data/backfill` 异步启动，`GET /api/data/backfill/progress`
  返回窗口化 K 线进度（窗口起止、已写入/无历史/失败、cursor、percent）；
  `POST /api/data/periods/rebuild` 由本地日线重建周/月线；
- 设置页：`GET/PUT /api/settings/keys` —— 密钥状态只回掩码与生效来源。
  `GET` 返回 Global 行 + 当前账户行（`scope=global|account`，行级 `immediate`、
  `secret`；密钥只有 `masked`，模型/网关用 `value` 回明文）；
  `PUT` 的 `scope` 缺省 `global`：global 写 config.json（重启生效，cloud 下 409），
  account 接受 3 个密钥 + `LLM_BASE_URL`/`LLM_BACKUP_URL`/`LLM_FAST_MODEL`/`LLM_DEEP_MODEL`
  （立即生效，未配置回落 global）（`web.dto.SettingsViews`）；
- 行情/账户读模型：单只/批量行情、K 线、自选、预警、画像、记忆、心法、报告列表/详情（含来源卡片）。
- 调度：系统任务（`/api/scheduler` 状态/手动触发/进度）与用户定时任务（列表/创建/暂停/恢复/
  取消/手动运行/运行历史）—— 响应体是 `web.dto.ScheduleViews`；
- 数据运维：采集（五种分支同一 record）、覆盖统计、新鲜度、就绪度、回填（启动/进度/停止）
  —— `web.dto.DataOpsViews`；就绪度的覆盖率与缺口截断口径与旧 JSON 逐字段一致（有单测钉住）；
- 记忆：`/api/memory` 的 `entries` 建模为 `web.dto.MemoryViews.Entry`（此前是 freeform）；
  单条与复盘（`/api/memory/{code}`、`/api/memory/{code}/reflect`、`DELETE`）建模为
  `MemoryDetail` / `MemoryReflect` —— 复盘响应改回传**复盘后的当前条目**（`entry`），
  不再用两种不同形状分别表示"已复盘"和"刚复盘"；
- 心法：`GET /api/playbook` 的 `entries` 由 freeform 改为具名 `PlaybookEntry`
  （`avgRet` / `holdoutSamples` / `holdoutHitRate` 用 null 表示"没有这个数"，不再用 0 / -1 哨兵），
  生成/验证/生效/撤回四条动作各自建模（`web.dto.PlaybookViews`）；
- 命令：目录/执行/审计建模为 `CommandDescriptor` / `CommandResult` / `CommandAudit`
  （`web.dto.CommandViews`）；`NEEDS_APPROVAL`/`DENIED` 的 HTTP 映射（409/403）写进响应表，
  409 的确认体是 `CommandNeedsApproval`；
- 监控：`/api/watch`、`/api/analysis/health`、`/api/health/all`、`/api/datafeed`、
  `/api/data/sources`、`/api/analysis/stats`、`/api/strategy/health`、
  `/api/precompute/readiness|tech-status`、`/api/pulse/{code}` —— `web.dto.MonitorViews`。
  `/api/datafeed` 的 `?detail=adapters` 不再改响应形状（主题与适配器一起返回），
  `adapterCount` 现在真的是适配器数（旧值其实是主题数）；
  `/api/data/sources` 是只读运行时数据源台账：按注册顺序返回 `sources[]` 与可用 `profiles`，
  支持 `topic` / `market` 过滤，过滤为空是 200 + 空数组、非法参数 400，
  **不调用 healthCheck/fetch**，响应 `Cache-Control: no-store`；
- 行情细节：US/HK 的 quote/batch/kline/watchlist、自选概览、自选保存、预警增删、
  跨股对比、组合查询/执行、多空情绪 —— `web.dto.MarketViews`。CN/US/HK 现在共用
  `MarketViews.Quote`/`Bar`（旧实现三家各写一遍序列化），行情可空字段统一输出 null；
- 目录：`/api/roles` 与 `/api/abilities`、`/api/abilities/{id}/tools` ——
  `web.dto.CatalogViews`；
- 请求体：回答独立问题、审批决策、消息级回退从 freeform 改为
  `QuestionAnswerBody` / `ApprovalDecisionBody` / `RewindBody`；
- 诊断内的 `stockInfo` 建模为 `StockInfoView`（身份 + 交易所/板块/地区/行业/概念）；
- 维护：`ledger-import` / `ledger-backfill` 建模为 `LedgerImportResult` / `LedgerBackfillResult`
  （`web.dto.MaintenanceViews`）。**顺带修掉一个真 bug**：backfill 此前把 `JsonUtils.toJson`
  的字符串交给 `sendJson`，响应体是被二次编码的 JSON 字符串；
- 字典：`Schemas.mapOf(valueSchema)` 生成 `additionalProperties: <schema>`；
  `LedgerStats.qualityCounts` 由 freeform 改为 `mapOf(integer())`（键随数据出现，值恒为行数）。
  其余 `byModel`/`byRole`/`byType` 等"值形状不一"的自由对象保持 freeform；
- 搜索 / 指标 / 系统指标：`/api/search`、CN/US/HK 三条技术指标、`/api/metrics` 与五条子指标
  （llm / debate / invalidation / channels / tool-freshness）。这些端点的响应体已从
  `Map<String,Object>` 换成 DTO（`web.dto.SearchViews` / `web.dto.MetricsViews` /
  `indicators.IndicatorViews`），DTO 是唯一构造点。

## 前端生成类型

`docs/openapi.json` 是唯一契约快照；前端类型由脚本生成，不手写第二份：

```bash
cd jujin-webui
npm run gen:api          # 重新生成 src/api/generated.ts
npm run check:api-types  # 只校验，漂移即失败（已绑进 npm run build）
```

store / view 的响应类型直接 import `src/api/generated`（行情、K 线、自选、诊断、
审批/问题/历史、账本、批量评分、报告）。只有未建模端点的视图模型仍留在本地，
例如指标序列与 `/api/search`；这些是待建模清单，不是第二份契约。

## schema 漂移怎么防

1. **生成 + 快照**：改路由或 schema 不更新 `docs/openapi.json` → `OpenApiSnapshotTest` 红。
2. **反向一致性抽样**：`ApiSchemaConformanceTest` 直接调用 handler，用真实 JSON 校验
   required/类型/数组（RunView / ChatAccepted / BatchStatus）。
3. **悬空引用**：`ApiContractCoverageTest` 扫描所有 `$ref`，components 里没有就红。

## 怎么加一条 schema

1. 在 `ApiContracts.defineComponents()` 里登记（复用 `Schemas.obj/req/opt/arr/ref`）。
2. 在对应域的 `define*()` 里用 `op(METHOD, path, summary, params, body, responses)` 声明。
3. 重新生成快照与前端类型：

```bash
bash scripts/gen-local-openapi.sh
```

4. review `docs/openapi.json` 的 diff —— 那份 diff 就是 API 变更单。

## 本地客户端未直接使用的 API（保留口径）

161 条本地 HTTP 路由是**公共/运维契约**，不等于 Web 全量消费。当前 Web、TUI 与
`bin/` 脚本只覆盖其中一部分；以下路由**不按“零客户端引用 = 死路由”删除**：

- **运维/观测**：`/api/health/all`、`/api/dag`、`/api/abilities*`、`/api/profile`、
  `/api/scheduler/status`、`/api/scheduler/{id}/status`；
- **数据运维**：`/api/data/collect|stats|freshness|readiness`、`/api/maintenance/*`、
  `/api/precompute/readiness|tech-status|tech|reset*`；
- **旧分析/监控**：`/api/analysis/latest|history|stats|batch/{market}|batch/status`、
  `/api/analysis/{code}/latest|trend|rerun`、`/api/backtest/latest`、`/api/compare`、
  `/api/strategy/*`、`/api/sectors/trend`、`/api/pulse/{code}`、`/api/sentiment/{market}`、
  `/api/watchlist/overview/{market}`、`/api/ledger/roles`、`/api/metrics`、
  `/api/metrics/debate|invalidation`、`DELETE /api/batch`；
- **Agent/自动化 API**：`/api/alerts`、`/api/portfolio*`、`/api/playbook*`、
  `/api/pm/{style}`、`/api/diagnosis-replay/*`、`/api/memory`（列表/删除）、
  `/api/schedules`（创建/取消）；
- **行情兼容封装**：`/api/quote/{code}`、`/api/us|hk/quote/{code}`、
  `/api/us|hk/watchlist`。

删除规则：只有同时满足“仓库内无调用、无 OpenAPI 公共承诺、无外部客户端契约”的路由
才可删除。按当前证据，唯一明确的兼容候选是 US/HK watchlist 两个行情封装
（可由 `/api/watchlist/{market}` + `/api/{market}/quotes/batch` 组合替代），
但在确认外部契约前不删。`/api/data/collect` 与 scheduler collect 有重叠，
但仍保留 `code`/`fundamentals` 独立 scope，不按重复路由处理。

## 仍未做的（P2-2 剩余）

- **所有 JSON 路由都已建模**。剩余 9 条全部是**非 JSON 路由**，按真实媒体类型输出
  （不套 JSON schema）：SSE 5 条（三个诊断流、`/api/events/stream`、
  `/api/sessions/{id}/events`）、CSV 导出 2 条、HTML 报告 1 条、DAG PlantUML 文本 1 条。
  这 9 条不是待办，而是"没有 JSON 形状可建模"。
  已对 run/chat-accepted/batch-status/命令目录/心法列表/单条记忆/行情/数据源/角色/站点
  做反向一致性抽样。
- 错误体沿用框架的 `{error, code, details?}`（2026-11-19 定案：不改 envelope 形状，只统一消费端）。
  前端已收敛到 `src/api/client.ts`，错误解析成 `ApiError(status, code, message, details)`；
  `scripts/check-api-fetch.mjs` 禁止其他文件裸 fetch（绑在 `npm run build`）。
- **freeform 已清零**。最后一批开放载荷改为**明确声明**而不是"待办"：
  - 工具参数（`ApprovalCall.args`）、命令参数与 `data`、`parametersSchema`/工具 schema、
    回测结果文件、错误体 `details` → `mapOf(anyJson(...))`：键由调用方/外部格式决定，
    值可以是任意 JSON（前端仍是 `Record<string, unknown>`）；
  - 盯盘事件/复核 → `WatchEvent`/`WatchReview`；`pulse.lastDiagnosis` → `DiagnosisHistoryRow`；
    回测结果列表 → `BacktestLogRow`（log.jsonl 的 16 个字段）。
  "键任意、值同型"的读模型继续用 `mapOf(...)`，前端生成 `Record<string, T>`。
- cloud 的 `/internal/v1/*` 是 BFF 入口，独立维护在 `contracts/cloud-internal.openapi.json`：`CloudInternalHttpModule` 提供 19 条聊天/会话/诊断/账单路由，`CloudClientHttpModule` 提供 87 条核心客户端路由（行情、自选、板块分析、持仓分析、报告、调度、指标等；不含回测/量化选股/批量评分/预计算/组合交易写入）；local 设置/采集/美股港股/回放不暴露。合计 104 ops。
- cloud 契约已清零通用 `object`：101 条与 local 同 handler 的操作复用 local 对应组件（metrics 域：`SystemReport`/`LlmReport`/`DebateReport`/`InvalidationReport`/`ToolFreshnessReport`，其余按 handler/DTO 同源）；3 条 cloud-only 路由中 `/metrics/storage` 用 `StorageStatsView`，`/chat/stream` 与 `/billing/turns/{sessionId}/{turnId}` 用独立定义 `ChatStreamRequest`/`TurnBillView`。`check-contracts.py` 对裸 `object` 成功响应零容忍。
