# API 契约与 OpenAPI（2026-11-19）

> 审计 `docs/audit-2026-11-18.md` P2-2 的 schema 层收敛记录。
> 目标不是"再手写一份文档"，而是**从代码生成、可校验、覆盖率只能升**。

## 唯一来源

```text
HttpModule（真实路由表：method/path/handler）
        +
ApiContracts（schema 清单：components / 参数 / 请求体 / 响应）
        ↓
OpenApiDocument（渲染）
        ↓
docs/openapi.json（快照，OpenApiSnapshotTest 比对）
```

- `jujin-agent-app/src/main/java/com/jujin/agent/web/openapi/ApiContracts.java`：契约清单。
- `OpenApiDocument.java`：生成器；未建模路由自动补通用 JSON 对象并打 `x-unmodeled`。
- `docs/openapi.json`：**生成物**，不要手改。

## 覆盖口径

`docs/openapi.json` 根部有 `x-contract-coverage`：

```json
{ "total": 157, "modeled": 148, "unmodeled": 9 }
```

- **modeled**：有命名的 request/response schema（长任务、回测、重放、账本、行情、画像等）。
- **unmodeled**：仍是 `Map` 拼接；文档给出通用 JSON 对象 + `x-unmodeled` 原因。
  这不是"假装定义好"，而是显式待办。
- 非 JSON 路由（SSE/HTML/导出）按真实媒体类型输出（`text/event-stream` / `text/html` /
  `text/csv`），不会套 JSON schema。

覆盖率由 `ApiContractCoverageTest` 钉住：已建模数量下降、契约指向不存在的路由、
`$ref` 悬空都会让构建失败。

## 已建模域（148 条）

- 长任务：run 查询/取消、LLM 重放（提交/状态/CSV/取消）、quant 回测（提交/进度/结果/取消）。
- 状态面：批量评分（状态 + 荐股）、预计算、数据回填（含窗口/断点）、周/月线重建。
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
  `/api/analysis/stats`、`/api/strategy/health`、`/api/precompute/readiness|tech-status`、
  `/api/pulse/{code}` —— `web.dto.MonitorViews`。`/api/datafeed` 的
  `?detail=adapters` 不再改响应形状（主题与适配器一起返回），`adapterCount` 现在真的是
  适配器数（旧值其实是主题数）；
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
cd jujin-agent-frontend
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
3. 重新生成快照：

```bash
mvn -o -pl jujin-agent-app -am test -Dtest=OpenApiSnapshotTest -Djujin.openapi.update=true
```

4. review `docs/openapi.json` 的 diff —— 那份 diff 就是 API 变更单。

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
- cloud 的 `/internal/v1/*` 别名（19 条）是 BFF 入口，不在本快照内（复用同一批 handler）。
