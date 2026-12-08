# Changelog — 架构演进轮次

> 最后更新: 2026-12-08 | jujin-agent v0.2.0
> 只保留最近 17 轮（R50 及以后）；更早的轮次在 `docs/archive/CHANGELOG-2026-11-earlier.md`。

## v0.2.0 架构重构基线（2026-12-08）

- Maven / WebUI / 契约 / 文档版本统一升级到 `0.2.0`；
- 完成 engine/local/cloud/bff 四层架构收敛，main source split package 清零；
- cloud-core/store 按 object/session/job/scheduler/market/account/diagnosis 拆域；
- engine account/ledger/scheduler/market/quant/cloud 入口完成 model/port/service 归位；
- engine-http-handlers 按 analysis/market/metrics/content/profile/runtime/ledger 分包；
- 新增 `scripts/check-split-packages.py`，把 main source split package 零容忍纳入 verify；
- 清理重复测试资产、修复旧 storage.db 守卫、归档已完成审计文档；
- 全量 clean coverage verify、WebUI build、契约和文档守卫通过。

## 职责边界清理与契约重建（2026-12-07）

- 清理 48 个源码空目录；Phase 0/旧架构/历史审计文档迁入 `docs/archive/`，
  当前 README、AGENTS、engine/local/cloud README 与运行手册改为实际路径；
- contracts 拆为 local-app / cloud-internal / external-app 三份：
  Cloud 105 条 `/internal/v1/*` route 与 BFF 18 条 external operation 均由真实
  Route/BffRoutes 校验，`check-contracts.py` 绑入 verify；
- 内部依赖守卫重写为 `scripts/check-deps.py`：动态发现 33 个叶子模块，按精确 FQN
  校验直接依赖、main/test scope 与死依赖；
- artifactId 统一为 `jujin-engine-*` / `jujin-local-*` / `jujin-cloud-*` / `jujin-bff`；
- 删除 `engine-object`，`FileObjectStorage` 迁入 local-storage；`BuildFreshness`
  迁入 local-app；CloudStartup 不再执行 local SQLite 布局守卫；
- 12 个离线导入 CLI 与 importer 实现完整拆入 `cloud-ops`；
  cloud-core/cloud-http/cloud-runner 不再带 SQLite driver；
- Cloud Runner 兼容旧 `agent.cloud.run-worker.enabled`，文档明确当前只注册
  `diagnosis.full`；
- engine 的部署分支改为注入 `HostProfile`，local `LocalHostProfile` 移出 engine；
- local HTTP/API 边界整体归位 local-http（HttpModule/filter/setup/settings/OpenAPI），
  local-app 只保留启动、组合与发行；
- BFF 拆为 http/json/security/model/port/auth/wallet/billing/storage 包；
  抽出 BffProxy，保留 virtual-thread HTTP executor；
- 新增 `jujin-local-adapters`，domain-specific 文件实现迁出 engine；
  assess/content/quant/market/memory/site 的 store/checkpoint 均改由 local primary
  绑定，engine-composition 仅保留 in-memory/空默认；
- `engine-testkit` 被 local/cloud 的 memory/portfolio repository contract 复用；
- `SessionStore` 拆出 `SessionRepository`：engine 保留事件流/三态/queue 领域语义，
  `FileSessionRepository` 迁入 local-adapters；engine 直接 host-path 注入清零；
- engine HTTP 包名对齐：`com.jujin.agent.web.* -> com.jujin.agent.http.*`，
  handlers 收口为 `com.jujin.agent.http.handlers`；
- 28 个 local HTTP route/handler 集成测试从 local-app 迁入 local-http 并启用；
- cloud 新增 `ObjectRecommendationStore`、`PostgresSectorHistory`、
  `ObjectEventBackfillStateStore`，对应端口不再落 in-memory/空默认；
- local-http 与 BFF 新增公开 `GET /meta` HostProfile 发现端点；local 路由 161/152、
  external-app 18 operations，OpenAPI 快照与契约已同步；
- WebUI 新增 `bff-generated.ts`、HostProfile helper 和 `check:bff-api-types`，
  external-app contract 漂移进入 build 检查；
- cloud-core 发布 PostgresTestSupport test-jar，删除 cloud-ops/cloud-runner 重复实现。
- `cloud-ops` 纳入覆盖率棘轮（55% 门槛）；
- engine-http-handlers 增加独立行情/评分 DTO 映射单测；
- cloud-core/store 拆出 object/session/job/scheduler 子包；
- cloud-core/store 再拆 market/account/diagnosis 子包，根目录仅保留 CloudDatabase；
- engine-session 增加 InMemorySessionRepository 领域单测（事件幂等/seq 续接/live 派生/
  消息归档/队列恢复/清理）；local-http/local-adapters/local-storage/engine-session 纳入覆盖率棘轮；
- 修正覆盖率门：engine 模块统一使用 local-app aggregate，避免本地集成测试被漏算。
- engine-http-handlers 按 analysis/market/metrics/content/profile/runtime/ledger 拆包；
- 最终结构收口：main source split package 常驻守卫、重复测试资产清理、
  重构状态文档标记完成；
- engine account/ledger/scheduler 完成 model/port/service 分层，market/quant/cloud 入口包收敛；
  main source exact split package 降至 0。
- BFF external contract 增补 `GET /bff/v1/sessions/{id}/events` SSE；
- WebUI 接入 HostProfile 动态 apiBase、登录页、Bearer/401 refresh、capability 路由过滤
  与 cloud fetch-stream SSE；前端 67 tests / build 通过。
- BFF 抽出 `BffHttpRouter`，`BffApplication` 521 → 257 行；
  产品确认一用户一账户，不做多账户切换；
- engine-assess / engine-http-support 持久化测试改用 @TempDir + StorageLayout，
  消除测试写真实 home 的隔离问题。

---

## 前端响应类型改由 OpenAPI 生成（2026-11-19）

- `ApiContracts` 补齐审批/问题/回退/对话历史之后，继续把前端手写 DTO 对应的
  嵌套形状命名化：`StockScore`、`BatchRecommendations`、`LedgerBucket`、
  `LedgerPendingRow`、`DiagnosisHistoryRow`、`AnalystReport`、`ReportDetail`；
- 建模路由 48 → 54，`x-unmodeled` 106 → 100；新增 `GET /api/batch/recommendations`
  与报告详情 schema；
- 新增 `scripts/gen-api-types.mjs`：从 `docs/openapi.json` 生成 `src/api/generated.ts`
  （66 个 schema）；`gen:api` / `check:api-types` 进 `npm run build`，契约漂移即失败；
- market/diagnosis store、Batch/Reports/SavedReports/Chat/Backtest 视图改用生成类型；
  只有未建模端点（指标序列、搜索、metrics）保留本地视图类型。

---
## 前端 API client 统一（2026-11-19）

- 新增 `src/api/client.ts`：base URL、JSON 头、query 拼接、204/空 body 语义，
  错误 envelope `{error, code, details}` → `ApiError(status, code, message, details)`；
- 15 个文件的 53 处裸 `fetch` 全部收敛（store / 组件 / 视图），页面只处理业务语义；
- 新增 `scripts/check-api-fetch.mjs`（绑 `npm run build`）：除 client 外出现裸 fetch 直接失败；
- 新增 11 个 client 单测（成功/204/错误 envelope/旧 `{error}`/非 JSON/headers/文本）；前端测试 23 → 35。

---
## 文档一致性守卫与文档瘦身（2026-11-19）

- 新增 `scripts/check-docs.py`：README/AGENTS 的模块数、DAG 节点与类型、
  路由注册/唯一路径、分析师数必须与 pom/图文件/HttpModule 一致，绑进 `verify`；
- `docs/refactor-state.md` 5919 → 418 行：只留基线、守卫边界、最近一轮（R67）、剩余与约束；
  历史迁 `docs/archive/refactor-state-history.md`（带索引）；
- `CHANGELOG.md` 8832 → 154 行：保留 R66–R50，更早的 274 轮迁
  `docs/archive/CHANGELOG-2026-11-earlier.md`；
- 清掉源码里 12 处 H2 时代的布局注释（公开库已是 5 个 SQLite），修正 README 的
  “9 模块基线”等过期表述；AGENTS 的 DAG 描述改为可机检的类型分布。

---

## R66 真实语料门禁修复（2026-11-18）

- `check-real-corpus.sh` 适配 AGENTS 当前触发线格式；
- 修复 `$THRESHOLD（` 被 bash 当成变量名导致的 unbound variable；
- 机械扫描 2/12，仍低于 12 条触发线。

---

## R65 CI 流水线与端到端冒烟（2026-11-18）

- `jujin-bff` 新增 verify workflow（PostgreSQL + 全量测试 + artifact）；
- `jujin-agent` 新增 smoke workflow 与 local/cloud/nginx 三个冒烟脚本；
- 真实 LLM 的 Cloud E2E 改为手动 `cloud-e2e.yml`，SSE 作 artifact；
- 新增 `docs/ci.md`。

---

## R64 TUI 剩余命令路由回归（2026-11-18）

- 新增 `TuiCommandDispatchTest` 4 例，覆盖报告/校准/导出/模型/数据/会话/定时任务/
  回测取消等命令的真实分发与端点；
- `/export` 验证真实写文件，`/sessions`、`/sched` 验证补全缓存刷新；
- 测试 Agent 2210 → 2214。

---

## R63 Cloud full 诊断并行化与 Nginx 生产验证（2026-11-18）

- 诊断图把催化剂、关键假设移到辩论后的并行段，风险三立场按轮并行（只读上一轮）；
  图节点 40 → 46，主链路少两段串行 LLM；
- `AgentLoop` 同一轮只读工具并发执行；manager 新增 `ask_analysts` 批量追问，
  一次扣预算、并发问多位分析师，写入/联网工具仍严格串行；
- 生产 Nginx 配置用临时证书 + 本机 BFF 实跑：`nginx -t` 通过，HTTP/2 SSE、
  `x-accel-buffering: no`、`/internal` 404 均验证；
- Cloud full 同账户：基线 546s，首轮并行化 524s；manager 批量追问实跑 77s
  （2 轮/3 工具，原 92–128s）。后续 554s/654s 的慢样本由单节点 LLM 尖峰主导
  （observer 103s、plan 102s、debate 70s），provider 延迟方差仍是主要噪声。

---

## R62 基础设施调度自动选主与任务级锁（2026-11-18）

- 新增副本级 `SchedulerLeasePort`（cloud PostgreSQL 选主，local 单进程内存）；
- 新增任务级 `SchedulerJobPort` 与 `cloud_scheduler_run` 跨副本 run 账本；
- `/api/scheduler` 返回 leader/租约/最近 run；TUI 补全会话与定时任务 id；
- 新增 V18 迁移与 14 个测试。

---

## R61 D14 评分缓存启用与 AnalystBase 组合化（2026-11-18）

- 生产工厂启用磁盘评分缓存；原子写入、按文件时间清理历史 as-of 缓存；
- `AnalystBase` 的执行状态/LLM 预算/模板抽到 `AnalystRuntime` 组合组件；
- 新增缓存测试 2 个，测试 Agent 2190 → 2192。

---

## R60 BFF 旧计费表 drop 与告警 A1–A3（2026-11-18）

- 删除 `bff_billing_reservation` / `bff_model_price`；
- 增加账单超时 AlertPort/Webhook、签名、失败重试与投递状态；
- BFF 测试 16 → 20。

---

## R59 Cloud Agent 完整诊断 E2E 耗时基线（2026-11-18）

- Cloud full 600519 实测 546s / HTTP 200；历史基线 649s，300s 超时不合理；
- 新增 `scripts/check-cloud-diagnosis-e2e.sh`，默认 1200s 并校验最终 result；
- 文档记录 full 的 LLM 调用规模与缓存复跑行为。

---

## R58 P1-1 提示词去重与角色 ID 收口（2026-11-18）

- 抽出 `PromptRules.PM_DECISION_CORE` 与 `ANALYST_JSON`；
- 合并风险辩论与交易方案提示词；
- 删除旧 `role_*` 兼容映射；
- 新增 4 个去重测试，测试 Agent 2186 → 2190。

---

## R57 TUI P2 状态可操作、补全与错误出口（2026-11-18）

- `/status` 增加可执行命令提示；
- 命令/子命令 Tab 补全；
- `postApproval` 错误改走 Terminal；
- 测试 Agent 2184 → 2186。

---

## R56 回测取消与定时任务运行/暂停（2026-11-18）

- 回测服务支持协作式取消，状态 `CANCELLED`，TUI 增加 `/bt cancel`；
- 定时任务支持暂停与手动运行，TUI 增加 `/sched pause|run`；
- 路由 149 → 152；测试 Agent 2181 → 2184。

---

## R55 TUI 长命令安全与翻页（2026-11-18）

- `/backfill` 执行前确认；
- `/diag` 检查 SSE HTTP 状态并修正路径拼接；
- `/audit` 支持 limit/offset 翻页；
- `/sched runs <id>` 查看运行历史；
- 新增 5 个测试，测试 Agent 2176 → 2181。

---

## R54 TUI P1 事件、run/watch 与 HITL 过程流（2026-11-18）

- 补齐诊断、账单、上下文摘要、证据时效和接地告警事件渲染；
- 新增 `/run`、`/run-cancel`、`/watch`；
- HITL 最后决策后订阅恢复轮事件流，显示工具进度与正文；
- 新增 5 个测试，测试 Agent 2171 → 2176。

---

## R53 TUI 队列恢复与续订阅（2026-11-18）

- `/continue [sessionId]` 从 `lastSeq` 之后重新订阅事件流，恢复重启/其他客户端排入的队列；
- 状态接口增加 `lastSeq`；队列跑空自动停止；
- 新增 2 个测试，测试 Agent 2169 → 2171。

---

## R52 TUI 历史与回退确认（2026-11-17）

- 新增 `/history [sessionId]`，显示 turnId 与最近 rewind 点；
- `/rewind` 执行前要求确认，默认取消；
- 新增 2 个测试，测试 Agent 2167 → 2169。

---

## R51 TUI 批量审批与 /approve 简写（2026-11-17）

- `/approvals approve|deny` 支持一次处理全部待定调用；
- 新增 `/approvals approve-all`、`/approve`、`/deny`；
- 已决策调用不再重复提交；新增 2 个测试，测试 Agent 2165 → 2167。

---

## R50 TUI 待处理项直接动作（2026-11-17）

- `/approvals` 支持直接批准/拒绝；
- `/questions` 支持直接回答/撤回，并支持选项编号；
- 新增 2 个命令测试；测试 Agent 2163 → 2165。

---
