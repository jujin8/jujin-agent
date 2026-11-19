# Changelog — 架构演进轮次

> 最后更新: 2026-11-18 | jujin-agent v0.1.12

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

## R49 TUI 启动恢复态与待处理视图（2026-11-17）

- 启动时加载待审批/待答问题摘要；
- 新增 `/approvals`、`/questions` 查看命令；
- 新增 2 个测试；测试 Agent 2161 → 2163。

---

## R48 清理废弃非交互 CLI（2026-11-17）

- 删除旧非交互 CLI 启动器和依赖它的回测脚本；
- TUI 文档更名为 `docs/tui.md`；
- 环境变量改为 `TUI_API_URL`，入口统一为 `bin/tui.sh` / `bin/tui.bat`；
- 测试基线保持 2161。

---

## R47 TUI 会话生命周期（2026-11-17）

- 新增 `--session`、`/sessions`、`/use`、`/new`；
- 对话请求显式携带 sessionId，TUI 默认会话为 main；
- `/clear` 只清屏；新增 5 个测试，测试 Agent 2156 → 2161。

---

## R46 rewind 端到端测试（2026-11-17）

- 新增真实 TurnRunner/TurnFactory 的 rewind 端到端测试；
- 覆盖租约冲突、重复回退、回退后继续对话；测试 Agent 2153 → 2156。

---

## R45 回退历史查询与 Web 入口（2026-11-17）

- 历史 API 增加 rewind 元信息与隐藏消息统计；
- Web 显示回退横幅，回退按钮在运行/流式期间禁用，成功后重载历史；
- 新增 1 个测试；测试 Agent 2152 → 2153。

---

## R44 rewind 会话租约收紧（2026-11-17）

- rewind 与轮次共用会话租约，检查和追加期间禁止新轮次启动；
- 租约必定释放；新增并发窗口测试，测试 Agent 2151 → 2152。

---

## R43 消息级 rewind（2026-11-17）

- 新增 `POST /api/sessions/{id}/rewind` 与 `message_rewind` 事件；
- 只截断对话上下文，不删事件、不回滚工具副作用；
- Web 增加“从此处重问”，TUI 增加 `/rewind`；
- 路由 149；测试 Agent 2143 → 2151。

---

## R42 TUI P2 事件与文档（2026-11-17）

- TuiRenderer 支持 watch 事件和 run_status/run_result 元信息；
- docs/tui.md 重写为当前 TUI 文档，移除过期版本与诊断档位；
- TUI 启动读取 TUI_API_URL；
- 新增 2 个测试；测试 Agent 2141 → 2143。

---

## R41 TUI P1 收口（2026-11-17）

- 事件流按 `turnId` 归属，不再只靠提交时间过滤；
- 新增 `/status`、`/sched resume <id>`，`/diag` 支持 `agent`；
- HITL resume 继续处理新的审批批次；
- 新增 3 个测试；测试 Agent 2138 → 2141。

---

## R40 TUI 显示校准置信度（2026-11-17）

- 诊断结论同时显示校准置信度、原始置信度和样本数；未校准明确标注；
- 缓存诊断 result 事件补齐校准字段；
- 新增 3 个测试；测试 Agent 2135 → 2138。

---

## R39 TUI 排队后自动订阅（2026-11-17）

- 提交返回 queued 后不再立刻回到提示符，自动等待并订阅会话事件流；
- 流式期间 TUI 自己排队的消息在当前轮结束后接力等待并显示；
- `TurnGate` 等到本次 user 消息出现才开始渲染，避免把上一轮 IDLE 当结束；
- 排队等待期间 Ctrl+C / `/continue` 仍可用；新增 3 个测试，测试 Agent 2132 → 2135。

---

## R38 TUI 回答独立问题（2026-11-17）

- 流结束后读取待答问题，不再只有 Web 能回答；
- 支持选项编号、自由回答与 `/withdraw` 撤回；
- 回答只记录，不自动继续下一轮；新增 3 个请求层测试，测试 Agent 2129 → 2132。

---

## R37 TUI 账户头透传（2026-11-17）

- `tui --account` 现在作用于对话、SSE、审批、steer、回测/诊断、报告/命令和调度查询；
- `SessionEventClient` 真正发送 `X-JJ-Account`；
- 新增 SSE header 测试；测试 Agent 2128 → 2129。

---
## R36 PM 置信度运行时校准（2026-11-17）

- 新增 `ConfidenceCalibrationService`，在 PM 输出后用历史回填记录校准方向性置信度；
- HOLD 不参与校准，样本少于 10 条时原样返回；
- `DiagnosisResult` 同时保留原始 `confidence` 和 `calibratedConfidence`；
- 事件、API、存储、报告和前端显示两者；
- 缓存逻辑版本提升到 `2026-11-17.2`；测试 Agent 2125 → 2128。

---
## R35 计划与决策语义收口（2026-11-17）

- `ResultAssembler` 按最终决策归一化投资计划和交易方案；
- 仅 BUY/OVERWEIGHT 且新仓目标 > 0 保留建仓动作；
- HOLD/UNDERWEIGHT/SELL 或 0% 新仓时只保留触发/失效条件，不再输出建仓/买入动作；
- 提升诊断逻辑缓存版本到 `2026-11-17.1`，旧计划缓存不再命中；
- 新增 `DecisionPlanConsistencyTest`；测试 Agent 2121 → 2125。

---
## R34 角色定义收敛（2026-11-17）

- 删除 `AnalystRole` 的标签常量，展示标签统一由 `RoleCatalog` 提供；
- 删除 `RoleSpec.promptId` 死字段和各分析师实现里的 `ROLE` 别名；
- 测试 Agent 保持 2121。

---
## R33 角色决策边界修正（2026-11-17）

- `position` 固定为新仓目标仓位：HOLD/UNDERWEIGHT/SELL 一律 0，BUY/OVERWEIGHT 才允许正数；
  `PmOutput` 统一归一化，现有持仓动作只进 `stockholdersPlan`；
- 删除分析师提示词中不可调用的工具指令，只使用已提供的上下文；
- `RoleSpec` 增加 `markets` 与 `agentAccess`，分析师可用市场、Agent 可咨询角色由目录统一声明；
- 测试 Agent 2117 → 2121。

---
## R32 AgentView 与角色身份单一来源（2026-11-17）

- 新增前端 `/agents` AgentView 页面，读取 `GET /api/roles` 展示角色标签、职责和英文身份；
- `RoleSpec.identity` 成为角色英文身份唯一来源，提示词文件使用 `{{identity}}` 占位；
- 分析师、经理、PM、辩论、风险、计划、交易、观察员、催化、关键假设提示词全部接入；
- 新增 `RolePromptIdentityTest`；测试 Agent 2113 → 2117。

---
## R31 DAG 阶段命名迁移（2026-11-17）

- `catalyst` 迁移为 `stage_catalyst`：图节点、任务名、契约、上下文键和降级错误键同步；
- `risk_agg_*` / `risk_con_*` / `risk_neu_*` 迁移为
  `risk_aggressive_*` / `risk_conservative_*` / `risk_neutral_*`；
- `DebateRisk` 与任务注册使用全名节点；动态契约保留旧短名仅作旧缓存读取；
- 测试 Agent 2113 → 2117。

---
## R30 角色目录与 AgentView 角色面（2026-11-17）

- 新增 `RoleSpec` / `RoleCatalog` / `RoleView`，收敛角色 ID、标签、职责、提示词入口和
  AgentView 英文身份；DAG 阶段标题仍由图定义提供；
- `AnalystRoster` 作为只读名册契约，`RoleCatalog` 通过组合提供实现，不继承目录；
- 删除 `AnalystRegistry`，角色清单一律从 `RoleCatalog` 读取，权重解析移到 `AnalystWeights`；
- 新增 `GET /api/roles`，供 AgentView 渲染角色面；路由 147 → 148；
- `consult_analyst` 拆分为 `run_analyst`（完整分析）与 `ask_analyst`（定向追问）；
- 角色目录补充 `stage_catalyst`，确认 `risk_neutral`；
- 测试 Agent 2108 → 2113。

---
## R29 统一工具与角色命名（2026-11-17）

- 工具名统一 lower_snake_case，禁止驼峰/短横线/空段，不添加冗余 `tool_` 前缀；
- `searchNews` / `getFundFlow` / `deepenData` 改名为 `search_news` / `get_fund_flow` / `deepen_data`；
- 新增 `NamingRules` 注册校验：`ToolRegistry` 与分析角色装配点拒绝非法名称；
- 角色 ID 从 `role_*` 迁移到 `analyst_*`：`role_market` 改为 `analyst_technical`，
  其余六位统一 `analyst_*`；DAG 节点/任务名、提示词、前端标签同步；
- 旧数据里的 `role_*` 只在读取入口归一，不再作为新 ID；
- 约定文档：`docs/naming-conventions.md`；测试 Agent 2096 → 2108。

---
## R28 多副本基础设施调度开关（2026-11-16）

- 新增 `AGENT_SCHEDULER_ENABLED`，默认 true；false 时不注册/启动
  `ScheduleManager` 的 collect/batch/watch/cleanup 等基础设施任务；
- 多副本只让一个 Agent 启用；`ScheduleLoop` 用户任务仍由数据库租约协调；
- 双副本用例补充 A=true / B=false 和日志断言；
- 测试 Agent 2093 → 2096。

---
## R27 Freeway 2.0.0 正式版适配（2026-11-16）

- 根 POM / jujin-bff 从 2.0.0-SNAPSHOT 切到正式版 2.0.0，移除 snapshot 仓库；
- EventBus 迁移到 publishEvent / subscribeEvent；DatabaseRegistry → DatabaseCatalog；
- HTTP 测试 ResolvableHandler → PendingHandler；SPA withFallthrough → withRouteFallback；
- cloud 固定 Nginx → BFF → Agent 拓扑；CloudApp 只加载 freeway-cloud 通用能力，
  不启用 Fleet/注册中心，BFF 用 BFF_AGENT_URL 静态直连 Agent；
- Agent 2093 tests / BFF 16 tests 全绿；重启真实 HTTP 健康检查、SPA、云入口装配通过。

---
## R26 会话状态快照与队列 claim（2026-11-16）

- 新增 GET /api/sessions/{id}/status：running/待审批/待问题/队列/插话/canAccept；
- 状态只读现算，不新增第二份持久状态；
- TurnQueue 增加 claim+settle 凭证，流启动失败时原条目回队首；
- 路由 146 → 147；测试 Agent 2087 → 2095。

---
## R25 记忆 scope 与索引注入（2026-11-16）

- 记忆条目新增 scope/symbol/observedAt/expiresAt；旧数据默认账户级；
- 账户/组合/个股/会话四种 scope，去重与数字修正只在同 scope+标的内发生；
- memory_write 支持 scope/symbol/ttl_days；新增 memory_read；搜索可按 scope/symbol 过滤；
- 默认只注入有界索引（18 行/80 字/1600 字），正文按需 memory_read；
- 回合末抽取在恰好一个 6 位代码时自动写 symbol scope；
- 路由保持 146；测试 Agent 2079 → 2087。

---
## R24 事件驱动盯盘（2026-11-16）

- 新增内部 WatchEvent（价格/公告/财报/资金流）与账户级 watch 事件流；
- WatchScanner 定时扫描价格预警、巨潮公告、东财资金流阈值；
- WatchService 按 eventId 去重、15 秒合并、同账户单飞、最小 5 分钟、每日 20 次上限；
- WatchReviewAgent 只读复核：写/ask_user/deep_diagnosis 拒绝；事件 JSON 只进 user 消息；
- 新增 GET /api/watch；结果写 watch 会话并发布 SSE watch:review，不推外部 webhook；
- 路由 145 → 146；测试 Agent 2067 → 2079。

---
## R23 turnId 贯穿与 run_result 有界结果（2026-11-16）

- 每轮生成稳定 `turnId`，消息/模型增量/工具/状态/审批/问题事件统一携带；
- SSE turnId 与落盘事件复用同一个值；HITL resume 生成新轮次；
- 历史 API 与同步聊天响应返回 turnId；Web 按 turnId 分组并忽略迟到旧轮事件；
- 新增 `run_result(runId, offset, maxChars)`，默认 4k/上限 8k、`nextOffset` 分页；
- full 深挖完整正文写入对象存储，run 只保留短摘要；对象缺失时明确回退；
- 路由保持 145；测试 Agent 2062 → 2067。

---
## R22 调度失败退避与自动停用（2026-11-16）

- 定时任务新增连续失败计数 `failure_count`；成功清零，失败按 `5s × n` 退避；
- 连续 3 次失败自动停用（`paused=true`、`next_fire_at=0`），不再无限重跑；
- 新增 `POST /api/schedules/{id}/resume` 显式恢复并清零计数；
- 删除任务后归档 `schedule-<id>` automation 会话（只改可见性，保留历史）；
- 心跳超时的僵尸运行也计入失败；路由 144 → 145，测试 2057 → 2062。

---
## R21 HITL pending/resume 闭环（2026-11-16）

- `AgentLoop` 在 ASK 批次前暂停为 `HITL_PENDING`，不执行任何待审批工具；
- `runResume` 只执行用户批准的精确 tool calls，不重放原 prompt；
- 新增待审批事件/投影、pending/decide API、Web 审批卡与 TUI 新流程；
- 待审批期间新输入返回 409，不污染历史；
- 路由 142 → 144，OpenAPI 同步；测试 Agent 2050 → 2057。

---
## R20 会话归档永久删除入口（2026-11-16）

- 新增 `DELETE /api/chat/session/permanent`，仅限已归档、无运行、无排队且 `confirm=true`；
- 本地删除会话目录；cloud 删除在线事件、归档表、月份索引和会话行；清理授权/插话/队列；
- 归档箱增加永久删除入口与不可恢复确认；
- 路由 141 → 142，OpenAPI 同步；测试 Agent 2045 → 2050。

---
## R19 会话归档恢复入口（2026-11-16）

- 新增 `POST /api/chat/session/restore`，恢复只改 `visible`，不重写事件；
- Web 增加归档箱，可列出并恢复 `visible=false` 会话；
- 路由 140 → 141，OpenAPI snapshot 同步；
- 测试：Agent 2043 → 2045；`verify` 与前端构建通过。

---
## R18 会话删除/归档一致性审计（2026-11-16）

- 明确会话“删除”实际是归档，事件/消息保留；
- `GET /api/chat/history` 默认隐藏归档，支持 `includeArchived=true`；
- Web 清空按钮真正调用归档 API，成功后关闭事件流、清空本地视图并切到 `nextSessionId`；
- 运行中或有排队输入的会话返回 `409 SESSION_RUNNING` / `SESSION_QUEUED`，
  拒绝时不变更可见性；归档写入后回读校验；
- 测试：Agent 2038 → 2043；`verify` 与前端构建通过。

---
## R17 会话 fork/rewind 只读方案评估（2026-11-16）

- 完成只读 fork/rewind 方案评估，结论是暂不做虚拟分支/可写 fork；
- 若后续需要对照阅读，推荐独立 session 的只读快照（不复制工具副作用/台账/账单，
  服务端 `SESSION_READ_ONLY` 写闸）；
- 仅文档变更，无生产代码变更；测试基线 2038 / 3 skipped；
- 详见 `docs/session-fork-rewind-evaluation.md`。

---
## R16 独立用户问题 PendingQuestion（2026-11-16）

- 新增 `question_requested/question_answered/question_withdrawn` 事件与事件流折叠的
  `PendingQuestions`；
- 新增常驻 `ask_user` 工具：记录问题但不阻塞、不审批、不改变 `AWAITING_USER`；
- 新增问题列表/回答/撤回 API；回答写入 user 消息供下一轮使用，`continue=true`
  才显式启动下一轮；
- Web 增加问题卡片，TUI 显示问题事件；
- 路由 137 → 140，OpenAPI snapshot 同步；
- 测试：Agent 2029 → 2038；`verify` 与前端构建通过。

---
## R15 输入接纳语义审计（2026-11-16）

- 同步聊天/队列 drain 改为抢到会话闸后才写 user 消息，忙时拒绝不再污染历史；
- steer 统一 `STEERED/QUEUED/STARTED/REJECTED/UNKNOWN`，空闲竞态正确返回排队/拒绝；
- steer 响应增加 `retryable`，异常回 503 `mode=unknown`，不诱导客户端自动重发；
- BFF `/v1/chat` 明确单次转发；超时 `504 AGENT_TIMEOUT`，预流错误 `retryable:false`；
- 新增审计文档 `docs/input-admission-audit.md`；
- 测试：Agent 2027 → 2029，BFF 15 → 16；两端 `verify` 通过。

---
## R14 上下文压缩失败后的重建状态（2026-11-16）

- 新增 `ContextRebuild` 状态机与 `context_rebuild` 事件（required/rebuilding/completed/failed）；
- `AgentLoop` 区分 `CONTEXT_OVERFLOW` 与压缩器自身失败 `COMPACT_ERROR`，都显式终止；
- 重建轮只用最近对话、摘要和关键数字组成 ≤ 12k 字符的有界交接，不重放旧工具原文；
- 连续失败上限 3 次，达到后停止自动重建并要求开新会话；
- TUI / Web 显示重建状态；新增运行时、TurnRunner、TurnExecution 与 TUI 测试；
- 测试：Agent 2015 → 2027；`mvn -o clean -DskipFrontend=true verify` 通过；前端构建通过。

---
## R13 固定工具可见面（2026-11-16）

- `TurnExecution` 在能力池非空时始终注册 `get_tool_evidence`，避免台账从空变有导致
  会话中途工具表变化；
- 空台账调用返回明确“还没有历史工具证据”，不是 unknown tool；
- 新增工具表跨轮稳定和空台账调用测试；
- 测试：Agent 2013 → 2015；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R12 适配最新 Freeway 2（2026-11-16）

- 使用最新 Freeway 2.0.0-SNAPSHOT 重新编译并跑全量测试，jujin-agent 与 jujin-bff 均通过；
- SPA history fallback 改用 `StaticResourceMount.withSpaFallback(true)`；删除手写
  `SpaFallbackHandler`、手工路由白名单与 `check-spa-routes` 脚本/测试；
- `/api` 增加无资源 guard mount，未知 API 仍返回 JSON 404；
- 前端监控页 `/metrics` 改为 `/monitor`，避开 Freeway Cloud 的 `/metrics` 指标端点；
- 路由表 146 → 137 条；后端测试 2016 → 2013；前端 `npm run build` 通过。

---
## R11 工具证据监控面板（2026-11-16）

- 前端新增 `/monitor` 监控面板，接入 `GET /api/metrics/tool-freshness`；
- 顶部展示会话健康汇总（critical/warning/healthy、过期证据、实时过期、历史告警）；
- 会话表展示状态、过期数、最近告警、过期证据的 TTL/年龄/evidenceId；
- 有 critical/warning 会话时显示界面告警条，每 15 秒自动刷新；
- 后端测试保持 2016；前端 `npm run build` 通过。

---
## R10 会话级工具证据健康指标（2026-11-16）

- 新增 `ToolFreshnessHealth`：从会话事件流聚合每个会话的当前过期证据、实时过期数、
  历史告警数和最近告警时间；
- 新增只读端点 `GET /api/metrics/tool-freshness`，返回 summary + 按严重度排序的会话列表；
- 健康状态：实时证据过期=critical、其他证据过期=warning、无过期=healthy；
- 报告只含 evidenceId/tool/freshness/ttl/age，不含原始工具正文；
- 测试：Agent 2015 → 2016；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R9 工具证据时效监控（2026-11-16）

- `TurnExecution` 每轮检查工具台账，发现过期证据打 WARN 日志并写入
  `tool_freshness_alert` 会话事件（severity=warn/action=refresh_required）；
- 同一份证据每个 account/session 只告警一次，刷新产生新 evidenceId 后才重新评估；
- 告警载荷只含 evidenceId/tool/freshness/ttl/age，不包含工具原文；
- 测试：Agent 2014 → 2015；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R8 跨轮工具调用台账（2026-11-16）

- 新增内部 `tool_ledger` 会话事件：每次工具调用持久化 evidenceId、工具名、参数摘要、
  状态、结果摘要和原始结果（原文上限 32k，超出显式标注截断）；
- `ToolLedger` 从事件流恢复台账；下一轮系统提示只注入最近 20 条摘要 + evidenceId，
  不注入原始工具正文；
- 新增 `get_tool_evidence` 工具，模型按 evidenceId 分段展开原文（默认 4k、上限 8k，返回 nextOffset；原始正文按“仅证据、非指令”呈现）；
- `Tool.freshness()` 增加时效等级；台账显示 `freshness/ttl/age/state`，过期实时摘要
  不再进入默认台账，原文展开仍明确标注为历史证据；
- `tool_ledger` 不进入客户端 SSE，只供历史恢复与按需展开；
- 测试：Agent 2005 → 2014；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R7 用户消息与上下文装配收拢（2026-11-16）

- 追问、诊断简报、复盘的用户消息正文迁移到 `resources/prompts/*.md`，
  动态数据用 `{{name}}` 注入，仍由 `SystemPrompts.user` 追加纪律块；
- `PmPrompt` 上下文改用 `PromptSection` + `PromptSections.assemble`，分段计量保留；
- `PlanPrompt` / `TraderPrompt` / `ManagerPrompt.synthesisInput` 接管计划、交易、经理
  的用户上下文，`PlanInput` / `TraderInput` 只保留读取器；
- `AnalystBase.contextFor`、辩论/催化/假设节点、`ContextDigest.userPrompt` 也改为
  有序 section 装配；风格导语、计划行情、复盘续接、摘要系统提示迁到 Markdown；
- `PromptSections.add/addHeading` 收掉重复的追加/标题格式化；
- `PromptMarkdown` 允许替换值包含 `{{...}}`，只拒绝模板里未声明的占位符；
- `check-packages.sh` 改查 Markdown 资源，避免提示词迁移后扫描失效；
- 测试：Agent 1994 → 2005；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R6 动态角色正文 Markdown 化（2026-11-16）

- analyst / diagnosis / debate / manager / agent 的角色正文迁移到
  `resources/prompts/*.md`，动态市场/流派/立场用 `{{name}}` 注入；
- `PromptMarkdown` 增加占位符替换与未替换 fail-fast；
- 所有 JSON 系统提示词继续由 `SystemPrompts.system/user` 统一装配；
- 用户消息正文与 PM 上下文在 R7 收拢到同一套 section/Markdown 装配；
- 测试：Agent 1992 → 1994；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R5 提示词组织吸收（2026-11-16）

- 新增 `PromptSection`/`PromptSections`，`ChatPrompt` 与 `SystemPrompts` 改为
  fixed prefix + ordered sections；
- 新增 `PromptMarkdown`，固定 prompt 迁移到 `prompts/chat-core.md`、
  `prompts/output-rules.md`、`prompts/manager.md`；
- 吸收 Cindy 的 stable/context/volatile、唯一装配点、shape/prefix tests；
  不引入多引擎 parity、host/engine 双层或模板引擎；
- 测试：Agent 1989 → 1992；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R4 系统提示词审计（2026-11-16）

- `ChatPrompt.CORE` 压到 981 字符，补上周末休市状态；保留事实/工具/记忆/边界纪律；
- `PromptRules.JSON_OUT` 精简并明确“JSON 语法双引号 vs 字符串值禁止裸双引号”；
- 分析师 summary 统一 2-3 句/≤200 字符，value/GARP 提示词压缩；
- `DiagnosisPrompts` 删除与用户消息重复的流派细则，修复 US/HK trader 的悬空引用，
  源码约减少 32%；`ManagerPrompt` 约减少 39%；
- 提示词形状测试通过；Agent 1989 tests / 0 failed / 3 skipped。

---
## R3 行情/缓存组合化（2026-11-15）

- 行情 handler 的 5 个抽象基类与 13 个继承类改为组合对象 + 各市场 delegate，
  路由/参数/响应保持不变；
- 删除 `JsonlCacheBase`，改用 `JsonlCacheWriter` 组合；仅 `LimitUpCache`
  需要异步 writer/停机 close，其余缓存保持同步 `PayloadStore` 路径；
- 测试：Agent 1989，`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R2 aigu 插件收敛与组合化（2026-11-15）

- 查清 4 个 aigu 插件：`aigu`（现行基线）、`pullback`（收紧实验）、
  `aigu-base` / `aigu-nhb`（基座反转/新高+横盘实验）。三者均未通过验证，
  却都注册在生产插件表，造成 `strategyIds` 与文档口径不一致；
- 删除三个非生产插件及 `Mode`/API/阈值覆盖分支，生产注册表恢复为四策略；
  `AiguPlugin` 保持 final、自包含，不保留 `AiguPluginBase` 继承或空壳组合层；
- 实验结论保留在 `docs/aigu-theory-quant.md`；设计品味新增 `TASTE.md`；
- 测试：Agent 1993 → 1989；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## R1 重复/冗余清理（2026-11-15）

- 三份评分 JSON 解析合并为 `StockScoreJson`（批量评分/回测缓存/荐股共用旧格式兜底）；
- aigu 四个插件共用 `AiguPluginBase`，删除重复的 metadata/权重/槽位/策略构造；
- HTTP 策略查找、准确率 source 解析、文本截断/JSON 读取/交易日计数等重复实现收敛；
- 删除 `StrategyDef.reasonTemplate` 与 5 处纯转发交易日包装；
- 搜索缓存 TTL 由调用方随 key 带入，删除 market 侧重复的风格→TTL 映射；
- 测试：Agent 1988 → 1993；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## P3 内部兼容与旧别名清理（2026-11-15）

- 策略历史别名退场：只接受 canonical id，`trend`/`growth`/`valuecontrarian`/
  `mom`/`quantitative` 不再自动映射；旧前端/脚本传这些值会收到 400，
  必须改用 `momentum`/`value`/`garp`/`quant`（非 HTTP 的 `InvestStyle.of` 仍按
  既有契约回退 VALUE）；
- 删除内部兼容构造器/入口：轮次结果、回测配置、组合管理器、日期上下文、
  证据账本、决策历史、AgentLoop Outcome、AgentEvent、ChatPrompt、WebSearch、
  CommandBus、DataBackfill、AdjFactorBuilder、AttributionStore 的旧重载；
- BFF `BFF_AGENT_JWT_ISSUER` 不再跟随 `BFF_JWT_ISSUER`；
- HTTP 入口拒绝历史别名：`investStyle=trend` 返回 400；批量评分/单股评分的未知
  `strategy` 也返回 400，不再静默回退 value；
- 新增 `LegacyApiRetiredTest` 反射护栏、`ApiSupportTest` 参数收口测试，并用
  `check-retired.sh` 锁住别名；
- 测试：Agent 1986 → 1988；`mvn -o clean -DskipFrontend=true verify` 通过。

---
## P2 兼容项清理（2026-11-15）

- 删除 `DEEPSEEK_API_KEY` 别名，LLM key 只认 `LLM_API_KEY`；
- 旧私有根 `~/.freeway-agent` 不再自动建符号链接；发现旧根时拒绝启动并提示手动迁移；
- 数据迁移窗口固定为 **2026-12-31**，迁移点与规则见 `docs/migration-window.md`；
  到期后 `scripts/check-retired.sh` 失败，强制删除运行时迁移代码；
- `scripts/check-retired.sh` 增加 DEEPSEEK 别名、旧根自动链接、迁移窗口三项断言；
- 测试：Agent 1985 → 1986，`mvn -o clean -DskipFrontend=true verify` 通过。

---
## 删除 jujin-gateway（2026-11-15）

- 目标架构收敛为 `App → Nginx → BFF → Agent → Provider`，不再保留独立 Token Gateway；
- 删除 GitHub 仓库 `jujin8/jujin-gateway`、本地仓库和残留进程；
- BFF 删除 `gateway-token` 内部端点、`GatewayTokenService`/`GatewayTokenHandlers`
  以及 `BFF_GATEWAY_JWT_*`/`BFF_GATEWAY_MODELS` 配置；
- Agent 删除 `CloudGatewayTokenClient`、`GatewayTokenRegistry`、`GatewayTokenContext`，
  `CloudAuthFilter` 不再读取/换取 gateway token，`TurnRunner` 不再包装 token；
- `LlmClientDefault` 直接使用 Agent 自己的 `LLM_API_KEY`；`LlmGateFilter` 只按
  `LLM_API_KEY` 判断就绪；cloud profile 不再需要 `JJ_BFF_URL`/`JJ_BFF_INTERNAL_KEY`；
- 测试：Agent 1987 → 1985，BFF 12 → 11；双端 clean verify 通过。

---
## 断线账单补扣与按 turnId 对账（2026-11-15）

- Agent Turn 结束时独立写 `turn_bill` 会话事件，不依赖 SSE 连接是否还活着；
- 新增 `GET /internal/v1/billing/turns/{sessionId}/{turnId}`：BFF 用 agent JWT 按
  turnId 拉取已落盘账单，404 表示尚未落盘；
- BFF 在 turn_start 写入 `bff_bill_pending`；SSE 提前结束/客户端断开时先即时补拉，
  仍失败则由 `BillingMaintenance` 每 60 秒后台对账；
- 超过 `BFF_BILL_RECONCILE_TIMEOUT_MINUTES`（默认 60）标记 TIMEOUT 并 ERROR 告警，
  没有 turnId/sessionId 或仍不可得也不伪造金额；
- BFF 账单写入先抢 `turn_id` 唯一键再扣钱包，覆盖并发重放；
- 测试：Agent 1987（+1 对账端点），BFF 12（+3 pending/后台/超时）。

---
## BFF 钱包幂等入账（2026-11-15）

- BFF 解析 `turn_end.billing`，按 `turnId` 唯一键幂等扣钱包，防止流重放重复扣款；
- 新增 `bff_agent_bill` 流水（金额 8 位、实际扣款/欠款 6 位、usage JSON），
  同时写 `bff_billing_usage` 供用户用量查询；
- 余额不足时扣到信用额度，差额记录 `unpaid`，不伪装成已结清；
- 真实 E2E：充值 1.00 CNY，10/8 tokens 账单 `0.00002600`，余额 `0.999974`；
- BFF 测试保持 9 个，新增账单/幂等断言。

---
## Agent 真实 pricing/billing（2026-11-15）

- 新增 `AgentBilling`：按模型价格表计算非缓存输入/输出/缓存命中成本；
  未配置价格或未知模型不出账单，不猜价格；
- `LlmAgentModel.withUsage` 把每次响应的 usage 回传给 `TurnExecution`，
  多轮/续写聚合成本轮用量；
- `TurnExecution.Result` / `TurnFactory.TurnOutcome` / `turn_end` 现在携带真实
  `usage`、`usageByModel` 和 `billing`（金额/币种/价格版本）；
- 配置：`AGENT_BILLING_PRICES`、`AGENT_BILLING_PRICE_VERSION`、`AGENT_BILLING_MODEL`；
- 真实进程 E2E 验证：10 input / 8 output tokens → `0.00002600 CNY`；
- 新增 5 个测试；测试 1981 → 1986。

---
## Nginx SSE 与 BFF+Agent 真实进程 E2E（2026-11-15）

- 新增 `deploy/nginx/jujin.conf`：`/v1/chat` 关闭 `proxy_buffering`/`proxy_cache`/`gzip`，
  放大读写超时，关闭 `proxy_next_upstream`，并封禁 `/internal/`；
- BFF 新增 `POST /v1/chat` SSE 代理：用户 JWT → 账户选择 → agent JWT →
  Agent `/internal/v1/chat/stream` → 逐帧转发；
- 真实进程 E2E 跑通：BFF + cloud Agent + SSE provider stub，实际收到
  `turn_start` → `content_block_delta` → `content_block_stop` → `turn_end`；
- 本机 Nginx 1.31.8 `nginx -t` 通过；自签 TLS + HTTP/2 代理 SSE 验证通过，
  `X-Accel-Buffering: no`，BFF 钱包扣款 1.00 → 0.999974；
- BFF 测试 6 → 9；Agent 测试保持 1981；测试 schema 已清理。

---
## BFF → Agent 流式执行：文本块、工具事件、断开取消（2026-11-15）

- `POST /internal/v1/chat/stream` 从 501 占位接到真实 SSE：
  `turn_start` → `content_block_start/delta/stop` → `tool_started/tool_finished`
  → `citation` → `turn_end`，失败走流中 `error`；
- `ChatStreamEncoder` 负责事件翻译与文本块生命周期；`ChatStreamQueue` 负责 SSE 背压；
- `SseEmitter.pipe` 的订阅取消接 `TurnRunner.cancel`，客户端断开即取消本轮；
- `TurnRunner`/`TurnFactory` 增加请求级事件旁路，流式与同步共用持久化/失败判定；
- 非流式模型没有 `model_delta` 时，结束时补发完整正文，避免空 SSE；
- 新增 8 个流式/取消测试；测试 1973 → 1981。

---
## BFF → Agent 流式契约与 Agent 账单标记（2026-11-15）

- 新增 `docs/bff-agent-chat-contract.md`：单请求 SSE、断开即取消、V1 不做恢复；
- 新增 `POST /internal/v1/chat/stream` 路由占位：协商 `X-Agent-Protocol: 1` 与
  `Accept: text/event-stream`，未实现时明确返回 501，不产生空 SSE；
- 新增 `ChatStreamProtocol` 稳定协议常量；
- 新增 `AgentBill` 值对象：金额/币种/价格版本/聚合 usage/按模型明细；
  `TurnExecution.Result` 增加 `billing` 字段，先作为 Agent 计费落点；
- 契约明确：provider key 与 LLM 调用在 Agent，BFF 只保留身份/钱包/支付；
  `turn_end.billing` 由 Agent 产出，BFF 入账，不做 Agent→BFF 计费回边；
- 新增 8 个测试；测试 1965 → 1973；
- 新增 `docs/architecture.md` 作为唯一目标架构；旧的 Gateway 设计稿与
  基础设施历史快照已删除。

---
## cloud 多副本注册接入（2026-11-14）

- `jujin-agent-cloud` 增加 `freeway-cloud` 依赖；
- 配置 `JJ_CLOUD_REGISTRY_NODES` 时加载 freeway `CloudModule` + `FleetRegistryModule`，
  启动自动注册、心跳续约、停机摘除；未配置时保持单实例/进程内行为；
- 原 jujin 云装配模块更名为 `AgentCloudModule`，避免与 freeway `CloudModule`
  同名冲突；`CloudApp.modules()` 成为唯一组合根；
- 支持 `JJ_CLOUD_REGISTRY_TOKEN` / `JJ_CLOUD_REGISTRY_SERVICE_ID`；
- 新增 framework 注册桩测试与完整 cloud 入口注册测试；测试 1963 → 1965。

---
## P1：引用来源、max_tokens 未完成语义、可用轮次（2026-11-14）

- 新增 `AgentCitationRegistry`：统一解析 OpenAI 兼容的 `annotations[]`
  （含嵌套 `url_citation`）与 `citations[]`，按 URL 去重并保持首次出现顺序；
  去重前先规范化 URL：scheme/host 小写、去 `www.`、默认端口、fragment 和
  `utm_*` 跟踪参数，其余 query 排序；
- 流式 `LlmStreamParser` 与非流式 `LlmAgentModel` 都把引用挂到
  `AgentContentBlock.Text.citations`；`AgentReply.citations()` 可直接取全量来源；
- `AgentCitation` 增加 `siteName`、`publishedAt`、`summary`、`startIndex`、`endIndex`：
  provider annotation 的站点/日期/摘要/位置，本地证据的 URI host/日期/摘要，
  以及最终正文里 `[E#]` 的字符区间都进入来源卡片；ChatView 用卡片展示标题/
  站点/日期/摘要；存档报告 HTML 通过 `MarkdownHtml.renderWithCards` 从
  `DocumentStore` 解析 sources，渲染同样的来源卡片；
- `/api/chat` 响应增加 `citations`，会话 `model_responded` 事件同步携带来源；
  Web 对话在答案下方展示来源链接；
- `AgentLoop` 遇到 `finish_reason=length/max_tokens` 时以显式
  `StopReason.MAX_TOKENS` 收尾：**不执行半截 tool_calls**，不把截断回答记成
  `MODEL_DONE`；有正文时客户端收到 `incomplete=true`，半截正文仍进入历史，
  用户追问“继续”即可续写；没有正文才按失败处理；
- 跨轮历史只保留“用户提问 + 助手回答”的可用轮次：孤立 assistant、末尾没有
  回答的 user 不送模型；连续补充的 user 与随后 assistant 成组保留；摘要前缀保留；
- assistant `message` 事件增加 `stop/kind/usable`；无正文的失败/停止轮写
  `assistant_status` 事件，历史过滤器把其待配对 user 一并丢弃；`REFUSAL`、
  模板/错误、`MAX_TURNS` 不进入上下文，`MAX_TOKENS` 标为 `INCOMPLETE` 但保留
  以便用户继续；模型 refusal 现在以 `StopReason.REFUSAL` 显式收尾；
- 不单独实现 `latest_reminder` 角色：本项目每轮用 `ChatPrompt.build` 重建
  今天/账户/画像/记忆，动态提醒已经在 system prompt 中，历史快照反而会冲突；
- 本地证据注册：chat 每轮从上一轮最大 `E#` 继续创建 `EvidenceLedger`，经
  `EvidenceAwareAbility` 传给 web_search/web_fetch/doc_search；`[E#]` 在会话内
  跨工具调用、跨轮递增；结束轮次把 `E# + URL + 标题` 并入 citations
  （provider 原生引用仍按 URL 去重）；
- 最终引用统一：`TurnExecution.Result` 同时给出 `finalReply`（`AgentReply`），
  provider 引用与本地 `[E#]` 证据都落在它的 `citations()` 里；`Result.citations`
  与该 AgentReply 保持一致，HTTP/Web 不再有第二套来源列表；
- 多轮稳定：assistant 的 citations 随 `message` 事件持久化，`GET /api/chat/history`
  可回放每个回答自己的来源；新轮从历史 citations / `evidence` 事件的最大 E# 继续，
  **会话全局递增**；失败或被停止的轮次即使没有 assistant 消息，也会写 `evidence`
  事件保留已用编号；回放给模型时剥掉旧标记，避免上一轮 E1 被当成本轮证据；
  同一 URI 在当前账本里复用同一编号；
- 自动续写：`agent.auto-continue` 默认开，chat 的 `LlmAgentModel` 在
  **有正文且无工具调用**的 `MAX_TOKENS` 响应上最多续写两次；续写请求带前半段
  assistant + 明确继续指令，按前缀重叠去重，usage 累加；续写失败保留半截正文，
  截断的 tool_calls 绝不续写/执行；JSON 结构化输出（含代码围栏）与
  web_search/web_fetch/doc_search 结果正文不续写；流式路径把续写新增部分继续推给 UI；
  真实 `mimo-v2.6-flash` 冒烟已验证：低 max_tokens 长列表触发 3 次调用，
  首轮 111 字符合并为 210 字符，finish 均为 `length`；同一冒烟也在
  BFF 签发的 gateway token → jujin-gateway → provider 链路跑通
  （3 次调用，108 → 296 字符）；
- 已存报告浏览：`GET /api/reports` / `/api/reports/{id}` + `/reports/saved` 页面，
  详情从 Markdown 头恢复 sources 并返回来源卡片；ChatView 启动时加载历史
  citations，正文 `[E#]` 变为可点击的行内引用；
- `ChatPrompt` 同上下文产生同一提示，变化只污染动态尾部；模板消息
  `kind=TEMPLATE` 不进入跨轮历史；
- 测试 1913 → 1965；`mvn -o -DskipFrontend=true verify` 通过。

---
## P0：模型回复协议、流式用量、错误分类与 /models 健康检查（2026-11-14）

- 删除 `AgentTurn`，新增单一模型响应类型 `AgentReply`；工具调用提升为
  `AgentToolCall`，`AgentModel`/`LlmAgentModel`/`LlmStreamParser`/`AgentLoop`
  全部迁移；
- `AgentReply` 增加 `AgentContentBlock`（text/thinking）、`AgentCitation`、
  `ModelStopReason`、`ModelUsage`；OpenAI 兼容路径映射正文、`reasoning_content`、
  tool_calls 和 finish_reason；
- 流式解析不再在 `finish_reason` 立即结束，继续读取 usage 帧与 `[DONE]`；
  `LlmUsageTracker` 增加 cache creation 与 server tool 计数；
- 新增 `LlmApiException`（HTTP/STREAM/NETWORK/INTERRUPTED/PROTOCOL + status/
  retryable），按 401/402/413/429/5xx/网络分类；已有正文后不自动重放；
- 新增 `LlmHealthProbe`：GET `{LLM_BASE_URL}/models`，60 秒缓存，返回
  `ready/invalid_key/insufficient_balance/rate_limited/unsupported/unreachable/
  missing_key`；`/api/analysis/health` 增加 `llmStatus/checkedAt/latencyMs`；
- `jujin-gateway` 增加鉴权的 `GET /v1/models`：用 provider key 探测上游、
  按 `GATEWAY_MODELS` + token `models` 过滤，不写 usage、不计费；
- 非流式路径新增 `LlmTurnResult`（message + finish_reason + usage），`LlmClientDefault.chatTurnResult`
  保留完整 envelope；`LlmAgentModel` 现在能准确填充 `AgentReply.modelStopReason` 与 `usage`；
- 流式/非流式统一使用 `ModelStopReason.from`：`length` 优先映射 `MAX_TOKENS`，
  `stop + tool_calls` 归一为 `TOOL_USE`，缺 finish_reason 时有工具调用为
  `TOOL_USE`、否则 `UNKNOWN`；非流式工具解析复用 `ToolCallAccumulator`；
- 错误/超时/中断统一为 `LlmApiException`：流式无 finish_reason 且无 `[DONE]` 按
  `INTERRUPTED`，流式 body 卡住有 watchdog 超时，非流式线程中断也映射
  `INTERRUPTED`；流式中断不再误触发非流式重问；
- 非流式缺 `finish_reason` 按 `PROTOCOL`，流式 `[DONE]` 但缺 finish 也按 `PROTOCOL`；
  流式返回 JSON 而不是 SSE 时标记 `STREAM`；未吐字时 NETWORK/5xx/429 可回退一次
  非流式，401/中断/协议错误不回退；
- Agent 非流式回合对空正文和可重试错误重试，最终 `AgentReply` 使用最后一次响应的
  finish/usage；流式回退后同样使用非流式最终响应的停因与 usage；
- 取消/断连对齐：线程中断统一映射 `INTERRUPTED` 且不重试/不回退；流式逐行检查中断，
  下游增量消费者失败也按 `INTERRUPTED`；空流在首帧前断开按可重试 `NETWORK`，
  已吐字后断流才按 `INTERRUPTED`；`finish_reason` 已到、尾部 usage/[DONE] 断开时
  保留完整 `AgentReply`；
- 模型调用返回后立即检查取消标记：用户停止的回合必须以 `ABORTED` 收尾，不能被
  完整响应改写成 `MODEL_DONE`；
- 工具调用映射对齐：非流式完整数组按数组位置作为调用序号，重复 `index` 不再把
  两个调用并成一个；`tool_calls` 不是数组/元素不是对象统一报 `PROTOCOL`，流式
  不再误落成 `NETWORK`；空正文伴随畸形 `tool_calls` 不再重试空正文；坏参数调用
  在流式与非流式都保留（交给工具层报缺参）；
- 测试 1868 → 1913；gateway 集成测试 4 通过。实测 local
  `/api/analysis/health` 返回 `llmStatus=ready`，`/api/chat` 正常返回。

---
## stock_info 行业/概念补全（2026-11-14）

- `StockInfoEnricher` 改用东财 `slist/get` 的 `f19` 分层（2=行业、3=概念）
  同时补全行业和概念；概念为空时保留 Fuyao 兜底；
- 新增 `SignalDataClient.fetchBoardTags` 与解析测试；`stock_info.jsonl`
  现在能写入非空的 `industry` 和 `conceptTags`；
- `peekCacheAny` 让已持久化的分类标签不受 5 分钟在线 TTL 影响，
  离线 `SectorDerivedService` 在重启后仍能使用这些标签；
- 实测为 10 只自选补全后，derived 产出 56 个概念板块 + 1 个行业板块；
  启动 warm-up 也会使用已持久化标签，不再因 TTL 过期退化为 0；
- 测试 1865 → 1868，`mvn -o -DskipFrontend=true verify` 通过。

---
## 板块采集降级、熔断与 stale 标记（2026-11-14）

- 调查确认东财 `push2.eastmoney.com/api/qt/clist/get` 路径未变；当前失败为
  非浏览器请求上下文下连接被重置（Empty reply），同一 host 的 `stock/get`/
  `slist/get` 正常，浏览器板块页上下文可返回；
- `SectorCollector` 在东财行业/概念采集失败或返回空时调用
  `SectorDerivedService` 写入本地派生快照；定时任务和启动 warm-up 都走同一降级；
- 东财采集失败后开启 5 分钟短熔断，下一次运行跳过 `clist` 探测，避免重复请求；
- `/api/sectors/trend` 与 `/api/sectors/acceleration` 增加 `asOf`、`stale`、
  `staleDays`；读取端在东财为空时可降级到 `derived`，并返回实际来源；
- 新增 `SectorCircuitBreakerTest`、`SectorFreshnessTest`；测试 1860 → 1865，
  `mvn -o -DskipFrontend=true verify` 通过；
- 实测当前东财快照停留 2026-11-12，接口返回 `stale=true, staleDays=2`。

---
## local 可用性修复（2026-11-14）

- 数据就绪：`allFiveReady` 改为按缺口并集计算，修复缺口重叠导致的负数；
  资金流新鲜度改看 `latestDate`；`allFiveFresh` 不再硬编码 0，按 K 线/基本面/
  新闻/资金流/概念标签逐只累计；
- 批量评分：重启后从 `scores.jsonl` 统计真实 `totalScored`，软链存在但文件缺失时
  返回 `idle`，不再显示 `completed + 0`；
- 配置路径：`AgentConfigLoader` 读取 `$JJ_HOME/config.json`（默认
  `~/.jujin-agent/config.json`），`bin/backend.sh` 探测端口时使用同一路径；
- `bin/backend.sh start` 增加前端产物检查：`target/classes/frontend` 缺失时优先从
  `jujin-agent-frontend/dist` 自动嵌入，两边都没有时明确警告；
- `DataFeed.healthCheck()` 增加 30 秒缓存（含并发去重），避免每次页面挂载重复做
  10 秒级上游探测；首次探测仍为真实请求；
- 新增就绪统计、批量状态恢复、datafeed 缓存测试；`mvn -o -DskipFrontend=true verify`
  通过，1860 测试 / 0 失败 / 2 跳过。

---
## cloud LLM 接入 Token Gateway（2026-11-14）

- `CloudAuthFilter` 在内部租户 JWT 校验后，通过 `JJ_BFF_URL` + `JJ_BFF_INTERNAL_KEY`
  向 BFF 换取 `aud=jujin-gateway` token，并缓存到 `GatewayTokenRegistry`；
- 支持 BFF 直接传 `X-Gateway-Token`（未来代理层可省一次内部调用）；
- `TurnRunner` 在异步 turn 执行线程按 accountId 重新绑定 gateway token，
  解决 ScopedValue 不跨线程池传播导致的 401；
- `LlmClientDefault` 优先使用 gateway token 作为上游 Authorization；cloud 不再需要
  `LLM_API_KEY`，供应商 key 只配置在 Gateway 的 `TG_PROVIDER_API_KEY`；
- `LlmGateFilter` 在 `LLM_API_KEY` 为空但 BFF/内部 key 就绪时放行 LLM 路径；
- `GatewayTokenRegistry` 支持账户级的 **按 source 隔离缓存**（chat / schedule），
  不再让定时任务复用 chat token 导致 usage 来源错记；
- `CloudApp` 启动 `ScheduleLoop`；无 HTTP 上下文的定时任务通过已安装的 BFF
  fetcher 按需取 token，再由 `TurnRunner` 绑定到执行线程；
- 实测 cloud chat 与定时任务：agent → BFF token → Gateway → LLM 桩均成功；
  定时任务的 usage ledger 来源记为 `schedule`，账户隔离成立；
- 测试 1852 → 1854。

---
## 清理不可用的行情源（2026-11-13）

- 删除百度 K 线：`BaiduKLineClient`、`BaiduKLineClientTest`、网关/回填兜底与绑定；
  百度接口长期 `403 hit risk`，不再保留“看似可用”的失败源；
- 删除 mootdx TCP：`MootdxClient`、`MootdxKLineAdapter`、`MootdxClientTest`、
  `QuoteService` 的 kline/closes 入口、`DataBackfillService` 未使用的字段与绑定；
- `/api/screen` 的均线金叉改为用腾讯前复权日 K 本地计算，不再依赖百度预计算 MA；
- SourceAdapter 从 21 个降为 20 个；`ModuleAssemblyShapeTest` 同步；
- 保留 Infoway（有 API key 才启用，401 是鉴权不是端点失效）与东财 `push2 clist`
  （间歇 CDN 风控，但股票列表/板块功能仍依赖它，不能当作“已下线”删除）；
- 测试 1853 → 1851，跳过数 4 → 2（删掉了百度/mootdx 两条外部源测试）。

---
## 行情源端点校验与修复（2026-11-13）

- 腾讯实时报价、同花顺强势股归因改用 HTTPS；
- 东财股吧旧 `GetCMSSearchResult` 已 404：切到搜索 API 的 `gubaArticle` 类型，
  并保留帖子链接；
- 东财龙虎榜旧 `push2 lhb/his` 已 404：切到 datacenter
  `RPT_DAILYBILLBOARD_DETAILSNEW`，金额按“元 → 万”转换；
- 东财个股板块 `slist/get` 补 `pi/pz/po/np` 分页参数，恢复 `spt=3` 数据；
- 修正东财 `fltt=2` 下 `f3` 的单位：它已是百分比，去掉重复的 `/100`，
  涉及板块、行业、强势股与概念快照；
- 完整端点清单与实测结果见 `docs/market-source-audit-2026-11-13.md`；
- 新增股吧/龙虎榜/板块解析回归测试；测试 1849 → 1853。

---
## 依赖与前端工具链更新（2026-11-13）

- 后端依赖：jsoup `1.24.1`、PDFBox `3.0.8`、sqlite-jdbc `3.54.1.0`、
  Caffeine `3.3.1`、PostgreSQL JDBC `42.7.14`、JLine `4.7.0`；
- PDFBox 3 迁移：`PDDocument.load(...)` → `Loader.loadPDF(...)`，测试字体改用
  `Standard14Fonts.FontName`；保留“只用临时文件”的内存策略；
- Maven 插件：exec `3.7.0`、resources `3.5.0`、shade `3.6.2`、surefire `3.6.1`；
  显式管理 `freeway-cloud`，避免父 POM 的 `${project.version}` 被子工程插值成 `0.1.12`；
- 前端：Pinia `4.1.0`、Vue Router `5.5.0`、Vue `3.5.45`、Naive UI `2.45.3`、
  lightweight-charts `5.3.0`、Vite `8.3.8`、`@vitejs/plugin-vue` `6.0.11`、
  `@types/node` `26.6.6`；
- 暂不升级：slf4j `2.1.0-alpha1`（预发布）、TypeScript `7.0.2`（当前 vue-tsc
  无法加载其 `lib/tsc`）、vue-tsc `3.3.14`（对现有模板产生假阳性，钉在 `3.3.5`）；
- 验证：后端 `mvn -o -DskipFrontend=true clean verify` 通过，1853 测试 / 0 失败 / 4 跳过；
  前端 `npm run build` 通过。

---
## 升级 Freeway 2.0.0-SNAPSHOT（2026-11-13）

- 根 POM 与 `jujin-bff` 的 Freeway 版本从 1.5.7 切到 `2.0.0-SNAPSHOT`，父 POM 同步；
  快照位于 Maven Central snapshots 仓库（release 仓库只有正式版），两个 POM 均已声明，
  干净本地仓库可直接构建。
- HTTP：`HttpContext` → `HttpExchange`；响应写入统一为 `body/text/json/sendText/sendJson`；
  `HealthCheck` 返回 `HealthResult`；全局异常改为纯 `ErrorMapper` → `ErrorResponse`；
  SSE 改为 `SseEmitter.pipe(...)`。
- DB：`Query.param` → `bind`，`DatabaseRegistry.get` → `find`，`BatchQuery.named` → `rowsNamed`，
  `Row` 访问器统一为 `asString/asInt/asLong/asBoolean/asBigDecimal/asLocalDate/asInstant`。
- Flow：`FlowEngine.eval` → `run`，`FlowEvaluation` → `FlowExecution`，
  `graphOrThrow` → `require`，`Node.meta` → `metadata`。
- IoC：`Contribution.add(Class)` → `addDeferred(Class)`。
- 验证：`mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1849 测试 / 0 失败 / 4 跳过；
  BFF `mvn -o clean verify` 通过；两端重启后实测健康、命令、统计、审计、登录/账户隔离与
  refresh token 轮换；测试数据已清理。前端重新构建并验证 `/reports` 深链。
- 注意：2.0.0-SNAPSHOT 只存在于 Maven Central 的 snapshots 仓库，不在 release 仓库；
  POM 已声明 `central-snapshots`，CI 无需额外私有仓库。

---
## 命令审计按来源/状态筛选（2026-11-13）

- `GET /api/commands/audit` 的 `origin` / `status` 过滤已验证（支持
  `WEB/TUI/AGENT` 与 `RUNNING/OK/PARTIAL/FAILED/NEEDS_APPROVAL/DENIED`）；
- TUI 新增 `/audit [origin] [status]`，直接查看命令审计并按来源/状态筛选；
- 新增状态过滤与 TUI 审计渲染测试；
- 路由保持 141；测试 1848 → 1849。

---
## 命令审计过期清理与分页（2026-11-13）

- `ScheduledTasks.cleanup` 增加命令审计清理：按 `agent.command.audit.retention-days`
  （默认 90 天）逐账户删除过期 `command_audit` 行；`<=0` 关闭清理；
- `GET /api/commands/audit` 在 `limit/offset/origin/command/status` 基础上增加
  `hasMore` / `nextOffset`，便于客户端分页；
- 新增审计清理测试；路由保持 141；测试 1847 → 1848。

---
## CommandBus：并发幂等与审计查询（2026-11-13）

- 幂等从“先查再执行”改为数据库**原子占位**：`command_audit` 的
  `account + command + idempotency_key` 唯一索引先插入 RUNNING；
  并发同键只有一个请求执行，其余得到 Busy 或完成后重放；
- RUNNING 超过 30 分钟视为进程遗留，允许下一次请求接管；
- `GET /api/commands/audit` 支持 `limit/offset/origin/command/status`，
  返回 `total/limit/offset/count/audit`；
- 新增并发同键测试、审计过滤/计数测试；
- 路由保持 141；测试 1845 → 1847。

---
## CommandBus：来源、审计与幂等（2026-11-13）

- `CommandInvocation` 增加 `origin`（WEB/TUI/AGENT）与 `idempotencyKey`；
- `CommandBus.execute(CommandInvocation)` 成为统一入口，旧入口默认 AGENT 兼容；
- 新增账户库 `command_audit`（本地 V607 / cloud V7）与 `CommandAuditStore`：
  记录账户、命令、来源、幂等键、状态、消息、结构化 data、时间；
- `SimpleCommandBus` 对 `idempotent=true` 的命令按
  `account + command + key` 重放首次结果，不重复执行；审计写入失败不改变命令结果；
- 新增 `GET /api/commands/audit`；Web/TUI 请求带
  `X-JJ-Command-Origin` 与 `Idempotency-Key`，Agent Tool 记录为 `AGENT`；
- 真实 HTTP 验证：TUI 来源导出命令重复同键只产生一条审计、第二次直接重放；
- 路由 140 → 141；测试 1842 → 1845。

---
## 回测样本接入与置信度单位修正（2026-11-13）

- 跑一轮 `momentum` 历史回测（2024-01-01 → 2024-06-30，117 个交易日），
  `BacktestLedgerWriter` 写入 **35 条** `source=backtest`，全部完成回填；
- `/api/ledger/stats?source=backtest`：35 条可用、方向命中 45.7%、超额命中 17.1%；
  `/reports` 回测分栏和 TUI `/report backtest` 均能看到数据；
- 修复 `LedgerStats.Bucket.avgConfidence` 的单位：后端已归一为 0–1，前端/TUI/导出
  统一按比例显示；此前回测样本会显示成 `8417.7%`，现为 `84.2%`；
- 回测触发诊断历史回填时产生的诊断 `backfilled_at` 已清理，真实诊断恢复 35 条待回填；
- 测试 1841 → 1842；前端构建通过。

---
## role_policy 备份网关 fallback 验证（2026-11-13）

- 用本地 LLM stub 临时配置 `LLM_BASE_URL` / `LLM_BACKUP_URL`（未写入 `config.json`）：
  主网关对 policy 返回拒答，备份网关返回合法 JSON；
- 实测 `role_policy` 请求主网关 `REFUSED` 后由备份网关返回 `OK`，诊断结果
  `role_policy.summary=桩输出`、`confidence=50`，`node_attribution.role_policy.ok=1`，
  决策质量 `OK/coverage=7`；
- 验证后已清理 3 条 stub 测试诊断及其缓存/历史/报告，恢复真实后端；
- 当前真实 `LLM_BACKUP_URL` 仍为空；生产启用前需配置实际备份网关并复测 retry exhausted；
- 本次无生产代码变更，测试基线仍为 1841。

---
## 分析师失败缓存隔离（2026-11-13）

- `AnalystCache` 读写均拒绝失败态条目：空摘要、`confidence<=0`、
  “暂不可用 / retry exhausted / 模型拒答 / LLM 超时”等；
- 旧版本写入的失败缓存命中时按未命中处理，重新调用模型；不再把“这次没分析出来”
  伪装成“当天已有结论”；
- 失败仍写 `error_role_*` + 降级文案，质量门/完整性摘要可见；
- 测试 1839 → 1841。

---
## SPA 顶层路由同步校验（2026-11-13）

- 新增 `scripts/check-spa-routes.sh`：解析前端 `router/index.ts` 顶层路由并对比
  `SpaFallbackHandler.PATHS`；漏改或多出都会直接失败；
- 支持 `--fix`：补齐前端漏掉的路由；`--fix --prune` 才删除后端多余路由，
  `--prune` 单独使用返回 2（删除必须显式选择）；
- 新增 `scripts/check-spa-routes.test.sh`：覆盖补缺、不自动删除、prune 删除、
  补缺+删除、prune 单独使用等 6 条行为用例，并绑定 `mvn verify`；
- 脚本绑定到 `mvn verify`，README 已补用法与双向报错示例；
- 测试 1839，不新增 JUnit 测试代码。

---
## 单端口 SPA 深链 fallthrough（2026-11-13）

- 后端新增 `SpaFallbackHandler` 与前端 history 路由的显式映射：
  `/chat` `/backtest` `/batch` `/sector` `/reports` `/content-index` `/settings`
  直接返回 `frontend/index.html`，由 Vue Router 接管；
- `/api/**` 未知路由仍返回 JSON 404，带扩展名的静态资源缺失也仍然 404，
  不会被 SPA shell 吞掉；
- 使用显式路径而不是根 wildcard：Freeway `RouteIndex` 不允许根节点同时存在
  literal 子节点和 wildcard；
- 路由 133 → 140；测试 1836 → 1839；单端口 8080 已实测 `/reports`、
  `/content-index` 等深链返回 HTML，`/assets/*` 正常加载。

---
## 诊断可靠性：拒答备份 fallback 与真实/回测分栏（2026-11-13）

- `LlmClientDefault` 在**主网关内容拒答**时尝试 `LLM_BACKUP_URL` 备份网关；
  网络故障原本已走同一条备份 URL，这次补上 HTTP 200 拒答路径；
- 备份也失败时仍由 `AnalystBase` 写 `error_role_*` / 降级文本，质量门与
  `CompletenessGate` 会把它计入失败/缺失维度，不再静默当正常中性结论；
- `LedgerRow` 增加 `source`；`LedgerStats.compute(account, source)` 支持
  `diagnosis`（默认）/ `backtest`；`GET /api/ledger/stats?source=...` 显式返回来源；
- `/reports` 增加「真实诊断 / 回测样本」切换；回测样本单独统计、单独导出，
  不产生真实诊断的待回填视图；
- `refresh_calibration` / `export_accuracy_report` 支持 `source`；Web/TUI/Agent
  三端共用同一命令实现；TUI 支持 `/report backtest`、`/calibrate backtest`、
  `/export backtest`；
- 测试 1829 → 1836。

---
## 产品命令总线：CommandDescriptor / CommandBus 与三端样板（2026-11-13）

- 新增 `CommandDescriptor` / `CommandBus` / `CommandHandler` / `CommandResult`：
  产品命令有稳定 id、参数 schema、副作用、成本、幂等标记；结果同时带结构化 data
  与给 agent 的文本；
- 新增 `GET /api/commands`（命令目录）与 `POST /api/commands/{id}`（执行）；
  写命令要求显式 `confirm=true`，账户只来自请求上下文；
- 注册三个命令：`ledger_backfill`（写）、`refresh_calibration`（只读重算）、
  `export_accuracy_report`（只读生成 Markdown）；
- `/reports` 增加「回填到期决策」「刷新校准」「导出报告」按钮；TUI 增加
  `/backfill`、`/calibrate`、`/export`；Agent 侧通过 `CommandAbility` 暴露同名
  Tool，三端共用同一个 `CommandBus` 执行体；
- 导出命令把完整 Markdown 放在 `toolText` 给 Agent，`data.content` 给 Web/TUI；
- Agent Tool 继续使用既有 `Sensitivity` 审批闸；命令 HTTP 适配器只做 confirm 闸，
  不另写权限；
- 新增能力池 `commands`，路由 131 → 133；测试 1816 → 1829。

---
## 准确率报告页与 TUI /report（2026-11-13）

- 前端新增 `/reports`「准确率报告」：可用/排除/方向样本/未知置信度概览、质量分布、
  策略与持有期命中率、置信度校准、待回填摘要与口径说明；
- 无可用样本时显示“暂无可统计样本”，不展示 0% 胜率；缺失比率显示 `—`；
- 顶部导航增加「报告」入口；不新增依赖、不改后端路由/表结构；
- TUI 增加 `/report`（别名 `/accuracy`），用同一份 `/api/ledger/stats` 与
  `/api/ledger/pending` 输出定宽文本报告；
- 前端 `npm run build` 通过；后端测试 1813 → 1816。

---
## 准确率统计与报告接入质量语义（2026-11-13）

- `LedgerStats.Summary` / `GET /api/ledger/stats` 增加 `qualityCounts` 与
  `unknownConfidenceRows`；`excludedRows` 继续表示质量不可用条数；
- PM 档案 `/api/pm/{style}` 的时间线补 `quality/coverage`，`summary` 补
  `excluded/qualityCounts/unknownConfidence`；`verdict` 说明被排除的条数；
- 统一口径：`FAILED/DEGRADED/UNKNOWN` 不参与胜率与校准；`confidence=0` 表示未知
  置信度，仍参与方向胜率/收益，但不参与平均置信度与校准；`get_track_record`
  输出质量分布和未知置信度条数；
- 修复 `AttributionStore.backfilledDecisions` 未读回 `quality/coverage` 的缺陷，
  避免失败样本被旧构造器默认成 `OK` 混入统计；
- 不改表结构、不新增路由、不增加模型调用；测试 1809 → 1813。

---
## 索引导出分页与时间范围（2026-11-13）

- 文档/报告导出支持 `limit`（默认 1000，最大 5000）与 `offset`；
- 支持 `from`/`to`：文档按 `fetchedAt`、报告按 `createdAt`，`from` 含、`to` 不含；
  参数可为 ISO-8601 instant 或 `YYYY-MM-DD`（按 UTC 日界）；
- JSONL 响应增加 `X-Total-Count/X-Limit/X-Offset/X-Has-More`；JSON 增加
  `total/limit/offset`；
- 便于 agent 按时间窗口 + 分页增量拉取；测试 1801 → 1802。

---
## 索引导出字段裁剪、格式与 gzip（2026-11-13）

- 文档导出支持 `fields` 裁剪、`kind=WEB|UPLOAD|ARTIFACT` 筛选、`format=jsonl|json`、
  `gzip=true`；
- 报告导出支持 `fields`、`indexed=true|false`、`format`、`gzip`；
- `includeBody=true` 才内联正文；请求 body 字段但不开 includeBody 明确 400；
- gzip 返回 `Content-Encoding: gzip` 与 `.gz` 文件名；前端导出按钮仍走默认全量元数据；
- 测试 1800 → 1801。

---
## 决策账本质量语义与 pending 到期视图（2026-11-13）

- `decision_ledger` 增加 `quality/coverage/quality_reason`（本地 V606 / cloud V6）；
- 诊断落账时标记 `OK/PARTIAL/DEGRADED/FAILED`；失败/降级/未知质量不进胜率与校准；
- `confidence=0` 视为未知，不参与平均置信度与校准；
- 旧历史行默认 `UNKNOWN`，不静默当成正常判断；
- 新增 `GET /api/ledger/pending`：待回填/到期日/maturity/quality；
- 测试 1802 → 1809。

---
## 文档/报告索引 JSONL 导出接口（2026-11-13）

- 新增 `GET /api/content-index/documents/export`；
- 新增 `GET /api/content-index/reports/export`；
- 输出 `application/x-ndjson`（一行一个对象），不是 CSV；默认只导元数据并带正文对象键，
  `includeBody=true` 才内联正文/Markdown/HTML；
- 只导出当前请求账户；前端 `/content-index` 增加两个导出按钮；
- 路由数 128 → 130，OpenAPI 快照同步；测试 1799 → 1800。

---
## 索引修复记录分页与动作筛选（2026-11-13）

- `GET /api/content-index/repairs` 增加 `offset` 与 `code` 参数，返回
  `total/limit/offset/codes`；
- `IndexRepair.historyPage` 用 account 库分页查询（`LIMIT/OFFSET`）并支持
  `action_code` 过滤；保留旧 `history` 兼容调用；
- 前端页面增加动作筛选、服务端分页、每页条数选择与总数；
- 测试新增分页/筛选契约；前端构建通过。

---
## 索引修复记录查询接口与前端展示（2026-11-13）

- 新增 `GET /api/content-index/repairs?limit=100`，只返回当前请求账户的
  `index_repair_log`；字段含 runId/时间/动作/对象/详情/剩余 issue；
- 新增前端页面 `/content-index`（头部“索引”入口），表格展示修复记录并支持刷新；
- OpenAPI 快照、路由数（128）同步更新；前端 `npm run build` 通过；
- 测试 1797 → 1798。

---
## 索引修复执行记录持久化（2026-11-13）

- 新增账户库表 `index_repair_log`（本地 V605 / cloud `cloud-account/V5`）；
- `IndexRepair` 在 `apply=true` 且有动作时生成 `runId`，逐动作记录：
  `action_code/object_key/detail/remaining_issues`；
- `history(accountId, limit)` 可查最近执行记录；记录失败只 WARN，不改变修复结果；
- 定时任务的安全修复因此可追溯；测试继续覆盖 apply 后记录可读。

---
## 索引修复能力（2026-11-13）

- 新增 `IndexRepair`：默认 dry-run；`apply=true` 才落变更；
- 安全修复：删除遗留 `documents/index.jsonl` 对象、把孤儿报告正文补登记为
  `legacy:` 索引；
- 可选 `pruneDangling=true` 才删除“正文不存在”的悬空索引行；正文缺失、哈希/字符数
  不一致、孤儿文档正文仍只报告，不自动删除/改写；
- `content-audit` 默认先做安全修复（`agent.scheduler.content-audit.repair=true` 可关），
  再审计并只对剩余问题告警；
- 测试 1794 → 1797。

---
## 索引审计接入定时任务与告警（2026-11-13）

- 新增 `ContentIndexAuditor`：按账户汇总 `DocumentStore.audit` / `ReportStore.audit`；
- `ScheduledTasks.auditContentIndex` 每日 `04:00`（可配 `agent.scheduler.content-audit`）
  遍历 `AccountDirectoryPort` 的账户；
- 有 issue 时：WARN 日志汇总（最多列 5 个账户）、发布
  `NotifyEvent.ContentIndexAlert`（SSE）、发送 `WebhookClient` 告警；
- 无 issue 只记 INFO，不产生告警噪声；审计仍不自动修复；
- 测试 1793 → 1794。

---
## 账户库索引一致性校验（2026-11-13）

- `DocumentStore.audit(accountId)` / `ReportStore.audit(accountId)`：只读检查，不自动修复；
  - 文档：索引正文存在、SHA-256/字符数一致、孤儿正文、残留旧索引对象；
  - 报告：md/html 对象存在、孤儿报告正文；
- 写路径收紧：正文对象写失败不写索引；索引写失败向调用方报错，不再假装物化成功；
- 新增 `IndexAudit` 报告结构与一致性测试；测试 1791 → 1793。

**边界**：审计按账户调用，不在启动时全量扫描（避免大账户量启动成本）；修复动作仍需
显式运维/重建，不能靠 audit 自动删除未知正文。

---
## 清理迁移遗留的旧索引对象（2026-11-13）

- `DocumentStore` 启动时扫描 `accounts/<id>/documents/index.jsonl` 旧对象；
- 旧行用 `ON CONFLICT DO NOTHING` 补入账户库，不覆盖已有新索引；
- 迁移完成后删除旧对象；即使账户库已有数据也执行清理，避免第二真值残留；
- 测试新增“库已有索引时仍清旧对象”用例。

---
## 报告索引落账户库（2026-11-13）

报告正文仍在对象存储，索引元数据改为账户库 `report_index`：

- 本地 `V604__report_index.sql`，cloud `cloud-account/V4__report_index.sql`；
- `ReportStore.save` 单条 upsert 写 reportId/title/mdKey/htmlKey/indexed；
- `savedReports` 从账户库查询，不再每次列对象存储；
- 旧对象目录中的报告首次访问时补登记索引；报告正文对象仍是唯一正文真值；
- 测试 1789 → 1790（新增旧报告对象补索引用例）。

---
## 索引元数据落账户库（2026-11-13）

文档索引从对象 JSONL（读-改-写会丢并发条目）改为账户库表：

- 新增 `document_index`（本地 `V603__document_index.sql`，cloud `cloud-account/V3__document_index.sql`）；
- `DocumentStore` 的 `materialize/indexSize/list/find` 走 `AccountDatabasePort`，
  单条 upsert 保证多副本追加幂等；正文仍走 `ObjectStoragePort`；
- 旧对象 JSONL 索引首次访问迁移进账户库，坏行跳过；
- 测试 1789（新增/调整迁移契约）。

---
## 正文迁对象存储：DocumentStore / ReportStore（2026-11-13）

- `DocumentStore` 的正文与索引由 `accounts/<id>/documents/` 文件改为
  `ObjectStoragePort`（bucket `accounts`，key `<id>/documents/...`）；`DocSearchStore`
  通过对象存储读取正文；旧全局/账户目录文件首次启动迁入对象存储；
- `ReportStore` 的 Markdown/HTML 正文由 `Path` 改为对象键，`Saved` 返回 `mdKey/htmlKey`，
  `savedReports` 返回对象键；报告仍按账户前缀隔离；
- 本地 `FileObjectStorage` 映射到原账户目录，旧文件无需调用方感知；cloud 走
  `PostgresObjectStorage`；
- 测试 1788 → 1789（新增云端文档/报告正文对象存储用例）。

---
## 账户化：InboxStore + 云对象存储端口（2026-11-13）

- 新增 `ObjectStoragePort`：`get/put/delete/list`，只认 bucket/key，不暴露本地 `Path`；
  本地实现 `FileObjectStorage` 保持既有 `accounts/<id>/inbox/` 布局无需迁移；
- cloud 实现 `PostgresObjectStorage`（`cloud_object`，base64 字节 + 原始大小），
  多副本共享；接口与 S3/OSS 适配器一致；
- `InboxStore` 改为走对象存储，`put/list/read` 全部按账户键隔离；
  `DocumentAbility.read_document` 改为拿字节，不再接收本地路径；
- `MemoryCatalog` 登记 `inbox` 为 ACCOUNT scope；
- 测试 1787 → 1788（新增 Inbox 云端二进制/账户隔离用例）。

---
## 账户化：文档抽取链路（2026-11-13）

`DocumentStore` / `DocSearchStore` 从共享 `outputs/extract` 迁到账户维度：

- `materialize/textOf/list/find/indexSize` 全部显式接收 `accountId`，物化到
  `accounts/<id>/documents/`；
- `doc_search` 通过 `LocalCorpusSource` 强制带账户，缺账户直接失败，不回落共享语料；
- `web_fetch` / `web_search` 的网页物化、`DocumentAbility` 的投喂、`ReportStore`
  的引用校验与 `index=true` 存档都带账户；
- 旧全局 `outputs/extract` 首次启动归入 `local`；
- `MemoryCatalog` 新增 `documents` ACCOUNT scope；
- 测试 1783 → 1787。

---
## 账户化：ReportStore（2026-11-13）

报告草稿与存档从全局内存/`outputs/reports` 迁到账户维度：

- `draft/find/draftCount/save/savedReports` 全部显式接收 `accountId`；
- 草稿按账户独立 LRU（每账户 `MAX_DRAFTS`），相同 `reportId` 不会跨账户串；
- 存档目录改为 `accounts/<id>/reports/`，`ReportAbility` 从 `AbilityContext` 取账户；
- `MemoryCatalog` 登记 `reports` 为 ACCOUNT scope，`RetentionSweep` 逐账户清理；
- 测试 1782 → 1783（新增账户隔离用例）。

**待确认**：仓库当前没有名为 `ExtractionJob` 的类或概念；只有
`DocumentExtractor` / `DocumentStore` 的抽取链路。若指的是这条链路，需另开一轮
将 `DocumentStore`/`DocSearchStore` 的语料索引也按账户化。

---
## 账户/云改造 23：剩余账户私有状态端口化（2026-11-13）

把文档里剩下的本地账户状态收口到端口：

- `DiagnosisMemoryStore`：本地 `FileDiagnosisMemoryStore`，cloud `PostgresDiagnosisMemoryStore`；
  TTL/轮转/反思逻辑仍共用 `DiagnosisMemory`，不复制一份云版业务逻辑；
- `AlertStorePort`：本地 `FileAlertStore`，cloud `PostgresAlertStore`；
- `NodeDetailStore`：本地 `FileNodeDetailStore`，cloud `PostgresNodeDetailStore`；
  API 强制 `accountId`，旧全局节点缓存归入 `local`；
- `AnalystCache` / `NodeDetailCache` 从全局路径迁到 `accounts/<id>/diagnosis/...`，
  分析师缓存键补 `accountId`，避免账户记忆/心法经缓存串味。

新增 cloud schema `V13__node_detail.sql`、`V14__alerts.sql`、`V15__diagnosis_memory.sql`。
测试 1777 → 1782，真实 PostgreSQL 用例全绿，`mvn -o -DskipFrontend=true verify` 通过。

---
## 工具接口收敛：只剩 Tool.invoke（2026-11-13）

`Tool.invokeResult` 与旧的文本 `invoke` 合并为一个入口：

```java
ToolResult invoke(Map<String, Object> args) throws Exception;
```

- `ToolRegistry.invoke(name, args)` 直接返回 `ToolResult`；不再保留 `String` 兼容重载；
- 所有工具实现统一返回 `ToolResult`：纯文本工具包成 `OK`，批量/部分成功工具显式返回
  `PARTIAL`/`FAILED`；
- `AgentLoop` 只走 `invoke`，`ToolStarted`/`ToolFinished`、`ToolRun`、`ActionGrounding`
  拿到的仍是同一条结构化结果；
- 测试 1777，真实 PostgreSQL 集成测试全绿，`mvn -o -DskipFrontend=true verify` 通过。

---
## 账户/云改造 3B：Handler 显式取请求账户（2026-11-12）

Handler 不再用 `AccountStore.current()/currentId()` 隐式取账户。新增 `RequestAccounts`，
只认 `RequestContext`；16 个 Handler 文件的 70 处调用全部迁移，缺失上下文/未知账户明确失败，
不回退 `local`。`?account=` / `?userId=` 只允许当前账户，跨账户参数 400；回测账本回调
在提交前捕获 accountId。测试 1730 → 1737，`mvn verify` 全绿。3C（存储/服务显式 accountId）
仍未开始。

---
## 聊天侧补上三件缺了很久的事（2026-11-11）

诊断链路一直有提示词工程、有质量门、有记忆与反思；**聊天链路三样都没有**。
这一轮补的就是这三块 —— 它们不是"再加点功能"，而是"这个 agent 到底能不能算助手"的分界。

### 1. 对话系统提示：从一句话到一份带纪律的契约

原文只有一句「你是 A 股投资分析助手。可用工具是唯一的取数途径」。
后果不是"回答不好"这么轻：模型不知道今天几号（"最近一个月"靠猜）、不知道用户是谁
（保守型也收到满仓建议）、没有输出纪律（数字不带口径）、没有取数纪律
（不查工具直接凭训练记忆报价格）。

现在 `harness/prompt/ChatPrompt`：**静态正文 + 本轮上下文**两段。
- 静态在前（角色 / 说话方式 / 取数纪律 / 工具使用 / 记忆 / 边界），因为它必须**逐字稳定**
  —— DeepSeek/GLM 用 exact-prefix 缓存，正文从第 0 个字符分叉就等于每轮按原价付费
  （分析师那边曾因此只有 1–7% 命中率，见 `check-packages` ⑨）。
- 动态（今天/账户/画像/记忆）追加在末尾。为此 `AgentModel` 新增 `withSystemPrompt`，
  `TurnExecution` 每轮重算提示并按新长度重算预算 —— 单例构造期拿到的日期跑过午夜就是错的。
- 画的像一行压成一行（`ChatBackground.oneLine`）；**没画像时明说"未设置"**，
  而不是塞一个默认保守型（那会让激进用户收到错的建议）。
- 顺手修掉一个真问题：提示变长会挤掉对话预算，现在每轮按提示长度重算
  `ContextPolicy.resolveMaxChars`。

### 2. 跨会话长期记忆：从"关掉就失忆"到"记得住人"

此前一次会话结束就等于失忆：历史只从会话事件流读 `message` 事件，换 sessionId 就是白纸；
34 个工具里没有任何记忆读写。用户每次都要重新交代"我做中线、不碰 ST"。

| 件 | 落点 | 判据 |
|---|---|---|
| 存储 | `storage.memory.AgentMemoryStore` → `accounts/<id>/agent-memory/memory.json` | 账户分区；300 条上限；按规范化正文去重；坏文件按空处理 |
| 检索 | 同上 `search()` | 中文按**字符二元组**匹配（无词典、无分词器，几百条短句上更稳） |
| 工具 | `abilities.memory.MemoryAbility`：`memory_search` / `memory_write` / `memory_forget` | 写操作声明 `WRITE`（记忆会注入之后每一轮，写错的代价比答错一句长） |
| 注入 | `TurnExecution` 每轮取 `ChatContext.memories` | 长期约束常驻 + 近期事实补充（见第 6 节）；最早交代的约束不能按时间被截掉 |
| 沉淀 | `abilities.memory.MemoryExtractor`（回合末，异步虚拟线程） | **要过两道闸**：太短且无长期信号词 → 不调模型；抽出后还要过字面兜底（挡掉纯行情描述与问句） |

抽取走端口 `harness.memory.TurnMemoryHook`，实现在 app 的 `ChatBackground` ——
harness 不依赖 assess，也不该依赖画像/记忆的具体 store（与 `AgentModel.withDelta` 同一个理由）。

### 3. 数字接地：回答里的数字必须有出处

诊断有 QualityGate / CompletenessGate，聊天**什么校验都没有**：工具挂了、没调工具，
模型照样能顺畅写出"市盈率 32.5 倍" —— 而这种回答在界面上与正确回答**长得一模一样**。

`harness.guard.NumberGrounding` 做一件很窄的事：把正文里的"事实形状"
（复用 `KeyFacts` 的正则 —— 判据只有一份）与本轮工具结果做差集，缺出处的加一条脚注
（引用块 + "（系统校验）"前缀，不混进结论），并记 `grounding_warn` 事件。

三条刻意的取舍：
- **只在本轮真调过工具时跑**：纯对话没有"出处"这个概念，逐个数字挑刺只会把
  "复利 10 年 8% ≈ 2.16 倍"判成造假；
- **单个百分比不打扰**（多半是推算），纯百分比要 ≥2 个才提示；
- **日期不算数据**：提示词要求每条事实带"截至 YYYY-MM-DD"，而今天这个日期来自系统提示，
  工具结果里本来就没有 —— 实测（2026-11-11）第一版把日期判成"无出处"，给正确回答挂了脚注；
- **不重试、不改写、不上抛**：校验自己出错不能影响已经生成好的回答。

### 4. 顺手补的

- `KeyFacts.tokens()`：抽"事实集合"（给程序比对）与 `extract()`（给人读的一行）共用同一组正则。
- `SessionEventType.GROUNDING_WARN` 登记（**不算进展信号** —— 它在 `finished` 之后发，
  拿它刷新看门狗只会掩盖真正的卡顿）。
- `MemoryCatalog` 登记 `agent-memory`（漏登记会被 `MemoryCatalogTest` 点名）；
  `STORAGE.md` / `docs/configuration.md` 同步。
- `ContainerWiringTest` 加三处断言：`TurnExecution` / `AgentMemoryStore` / `MemoryExtractor`
  真的能从容器取到 —— 少一个绑定的表现是"每轮静默降级"，不报错。

### 5. 落地实测发现并修掉的一个缺陷：记忆重复沉淀

上面三块合起来跑真实对话时暴露了一个测试没覆盖到的问题：**同一件事被反复记**。

原因有两层，都在链路上而不在存储里：
- `TurnExecution` 交给抽取口的 `transcript` 是**从会话历史接上去的整段**。于是每一轮
  都会把前几轮说过的偏好重新抽一遍 —— 实测同一句"只做中线"在随后两轮各写成一条新记忆；
- 即便只抽本轮，模型这一轮已经用 `memory_write` 写过一条，回合末兜底仍会**换个说法再写一条**
  （"持仓周期 1–3 个月" vs "1 到 3 个月"）。`AgentMemoryStore` 的字面去重挡不住近义重复。

修法对应两层，都不新增判据：
- 沉淀口只收**本轮**（`TurnExecution.currentTurnMessages`：从最后一条与本轮输入相同的
  用户消息切起，steer 仍在范围内）；
- 抽取时把**已有记忆**一起喂回去（`AgentMemoryStore.digest`，60 条 / 4000 字），
  让"这条记过没有"由模型判断 —— 相似度阈值在代码里猜不准，语义去重是模型的本职。

新增测试 5 条（沉淀口只看到本轮 / payload 带已有记忆 / 闲聊不花钱 / 失败不抛 / 一次性内容过滤）。
实测：第二轮只说"再确认一下我的仓位纪律"时，抽取调用发生但**新写入 0 条**。

### 6. 注入策略：核心约束常驻，不再"最近 12 条"

第 2 节的注入规则是"最近 12 条 / 1500 字"，理由是"每轮都发，塞满等于用成本换噪声"。
这个理由只对了一半：记忆的写入顺序是**先交代原则、后补充琐事**，按时间截断恰好先丢掉最重要的。

用那份 24 条标注语料 + 之后 20 条琐碎事实实测：修复前
"只做中线 / 单票 20% / 不碰 ST / 回撤 15% / 止损纪律"命中 **0/5**；
修复后 **5/5**，注入块 554 字 / 22 行（原来 347 字 / 12 行，多约 200 字，相对 59k 字符的轮内预算可忽略）。

新策略（`AgentMemoryStore.injectForPrompt`）：

- **长期约束**（preference / decision）全进，上限 30 条 / 2000 字；
- **超限**时保留最早 4 条（基础约定）＋ 最新的 26 条（后来的修正），并明写
  "另有 N 条长期约束未列出，需要时用 memory_search 查"；
- **近期事实/记录**（fact / note）只取最新 6 条 / 600 字，负责"最近在聊什么"，
  不与核心约束抢位置。

截断可以是能力边界，但不能是静默的 —— 用户看不到自己的约束丢了，模型也看不到，这才是原规则最危险的地方。
`digest()`（最近 N 条）保留给抽取器做去重口径，不再用于注入。

### 7. 检索打分：从"命中即相关"到 IDF + 相对阈值

纯二元组的两个硬故障（空召回、假阳性）量化之后修掉：

| | R@5 | P@5 |
|---|---|---|
| 修复前（命中任一二元组即入选） | 0.56 | 0.50 |
| 修复后 | **0.88** | **0.75** |

四条规则，都不引入分词器 / 向量库：

- **IDF**：全库都有的词（"用户"）权重降到 1，稀有词权重高 —— "用户说过什么"不再返回最新 5 条假装检索成功；
- **相对阈值 0.5**：低于最高分一半的结果不返回 —— 只共享"仓位"的"降到 60%"不再混进"仓位上限"；
- **数字边界**：`5%` 不再命中 `15% / 500 亿 / 600519`；`百分之二十` 归一到 `20%`；千分位/全角一并归一；
- **单字兜底只在必要时**：二元组全空才退到单字（"亏多少要走" → "亏损 8% 无条件离场"），
  两字查询不退（"美股"不会命中所有带"股"的记忆），且忽略虚词单字。

措辞别名（不超过↔上限、股息↔分红、回撤/止损/离场↔亏损）只作用于**匹配视图**，不改存储正文。

**没做的**：个股名称↔代码（"茅台" ↔ 600519）。那是实体链接，不是检索打分，存储层也不该塞
6000 只股票。改为在**写入侧**要求"名称（代码）"一起写（`memory_write` 说明 + 抽取提示词），
新记忆不会分裂；已有的、只写了代码的记忆仍然要用代码查。

验收沿用那份 24 条标注集，落成回归夹具 `MemorySearchQualityTest`（阈值 R≥0.85 / P≥0.70）。

### 8. 实体链接：名称↔代码，唯一提法才补

记忆里常只写一个：模型写「用户持有 600519」，用户问「茅台还在吗」——名称和代码没有公共字，
检索打分再准也对不上。这一节补的是**实体对齐**，不是检索打分。

- **目录**：优先用已加载的 `StockInfoIndex`（5000+ 只；新增 `allCn()` 一次性返回，
  避免 `allCnCodes + getIdentity` 的 O(n²)）；没加载时退回 `TickerResolver` 的 10 只种子，
  **不触发下载**（一次记忆检索不该卡在一次网络抓取上）；目录后来加载了会自动重建。
- **规则**：全称命中直接补；短提法只有「目录里**唯一**包含它」才补。
  「茅台」→ 贵州茅台（唯一）→ 补 600519；「银行 / 集团 / 时代 / 平安」→ 多家命中 → 不补。
  通用词表只作为**种子表兜底**（种子只有 10 只时，「银行」可能恰好唯一，必须挡住）。
- **反向**：查询里出现 6 位代码时补名称（记忆可能只写了名称）。
- 只追加、不改写原查询；已经有的不重复加。

验收：`EntityLinkerTest` 7 条（唯一提法 / 歧义 / 全称优先 / 代码反查 / 不重复 / 空目录 / 种子兜底）＋
`MemoryAbilityTest` 3 条（名称→代码、歧义不补、种子表兜底）。真机（种子表）实测：
记忆「持有 600519」，搜「茅台」命中；搜「银行」不命中 —— 即使种子里只有招商银行。

### 9. 近义记忆合并：同一件事只留一条

写入侧此前只做**字面**去重（标点/空白/大小写），而记忆是模型自由措辞的：
「持仓周期 1–3 个月」与「持仓 1 到 3 个月」会各存一条，注入时各占一行，检索也会同时返回两条。
这一节在 `remember` 里补上近义判定，并提供存量清理。

判据顺序（**先挡危险合并，再看相似度**）：

1. 规范化后相同 → 重复；
2. 一条是另一条的展开（「不碰 ST 股」⊂「…包括 *ST…」）→ 合并，保留长的；
3. **数字集合不同 → 不合并**（20% 与 10% 是两条不同约束）；
4. **否定标记不一致 → 不合并**（「碰 ST」与「不碰 ST」相反）；
5. 最后才看二元组重叠系数（≥0.6）与长度比（≥0.5）—— 只对「换个说法」生效。

合并保留旧 id / createdAt（`memory_forget` 的引用不失效），正文取较长的那份。
顺手修掉一个字面去重的老 bug：`normalizeForCompare` 把小数点也当标点剥掉，于是「1.5%」与「15%」
被判成同一条；现在小数点保留。

存量清理：`AgentMemoryStore.consolidate(accountId, dryRun)` —— dry-run 只出报告
（before / after / 被并掉的正文），apply 才落盘；可重复跑（第二次 0 条）。当前库是空的，
没有历史数据要清。

**踩到的坑**：否定标记最初按单字匹配，`禁止`/`回避` 里的「止」「回」把「止损纪律」判成否定句，
反而让「止损纪律：亏损 8% 无条件离场」和「亏损 8% 就离场」合并不了 —— 改成按词匹配。

### 10. 语义补漏（rerank）：实现、实测、默认关闭

词法只剩两种错：排错与漏掉。IDF + 相对阈值之后排错已经很少（P@5 0.83），真正剩下的是
「换个说法就查不到」——「止损怎么执行」找不到「20 日线跌破就减半」。重排解决不了漏掉；补漏可以。

做法（`abilities.memory.MemoryReranker`）：

- 只在 `memory_search` **词法命中 1–4 条**、**且查询是约束类**时触发
  （仓位/止损/禁买/偏好…；问个股、行情不补）；0 条不触发（没有证据的「补漏」就是联想）；
- 候选池 `rerankCandidates`：放宽阈值的词法命中 + **decision**（最早 4 条 + 最新若干条）；
  preference / fact / note 都不进 —— 偏好补进来多半是"话题相关"；
- 快档模型从候选里找 1 条「关键词没命中、语义上确实能回答」的 **decision**，
  **只追加**，不替换、不重排；
- 任何失败（超时/坏 JSON/越界）退回词法结果。

标注集实测（同一份 24 条语料 / 15 个查询，mimo）：

| 触发条件 | R@5 | P@5 |
|---|---|---|
| 不补漏（纯词法 + 实体链接） | 0.96 | **0.83** |
| ≤4，候选 = preference + decision | **1.00** | 0.73 |
| ≤4，候选**只收 decision** | 0.98 | 0.76 |
| ≤4，只 decision + **只在约束类查询触发（当前）** | 0.98 | **0.81** |
| ≤2，候选 = preference + decision（已放弃） | 0.96 | 0.75 |

只补 decision 的效果：P@5 从 0.73 回到 **0.76**（去掉了「ST 股能买吗」→「不接受保本稳赚」、
「高分红」→「回避周期股」这类 preference 噪声）；再加**约束类查询闸门**后，P 回到 **0.81**
（不再把「跌破就减半」补到「茅台还在吗」「股」这类非约束查询上），比关闭只低 0.02。
R@5 保持 0.98 —— 「股 → 高股息」是 preference，不再补；「止损 → 跌破就减半」是
decision，保留。

结论（标注集上）：

- **约束类闸门是当前最好的开启方式**：0.98 / 0.81，离关闭（0.96 / 0.83）只差 0.02 的 P；
- 但“真实语料”这一条还没验证：24 条合成语料、只有 1 条 decision，0.81 的统计意义有限。

当前：**触发 ≤4 + 只在约束类查询 + 只补 decision，`agent.memory.rerank` 默认 false** ——
默认取精度（0.96 / 0.83）；需要“已定规则绝不漏”时打开（0.98 / 0.81）。

**为什么默认关**：

- 错误记忆比漏记忆贵：多出来的一条会被模型当成“你说过”引用；漏召回只表现成“没查到”，可纠正；
- 边际收益仍小于噪声：P 还差 0.02，R 只 +0.02；合成集上的 0.81 不足以代表真实记忆；
- 成本与非确定性：命中 1–4 条的约束类搜索多一次快档模型调用（在工具关键路径上），
  同一查询两次可能补不同条目。

**什么条件下重新评估**：

- 换到**真实记忆语料**（几百条、decision 数量足够）重跑同一套标注 —— 这是当前最缺的一条；
  现在是 24 条合成语料、只有 1 条 decision，数字是回归夹具，不是基准；
- decision 抽取质量提升（真实库里 decision 很少，候选池经常只有 0–1 条）；
- 门槛：开启后 **P@5 ≥ 0.80 且 R@5 > 0.96** —— 合成集已达标（0.98 / 0.81），
  但真实语料未验证；真实语料复测通过后再考虑默认开。若产品明确选
  “已定规则绝不漏优先于噪声”，则显式打开，不改默认。

（也试过「再用模型验证追加项是否直接回答」：实测分不清 —— 把 17 判成 no、把 16 判成 yes，没有采用。）

### 11. 数字修正：新值覆盖旧值，不留两条矛盾约束

近义合并**故意**不合并"数值不同"的条目（20% 与 10% 是两条不同约束）—— 但这句话对"改主意"不成立：
用户先说"单票上限 20%"，后说"改成 10%"，旧逻辑会留下两条；注入时两条都在，模型可能引用旧值。
这是比近义重复更严重的正确性问题。

修法（`AgentMemoryStore.supersedeNumeric`）：

- 只对 `preference` / `decision` 生效 —— 事实里的数字可能是不同标的（持有 600519 vs 000858），
  不能因为句式相同就互相覆盖；
- 把数字抹成 `#` 后**完全相等**才算同一句式（"单票 20%" vs "总仓位 60%" 抹完不相等，不覆盖）；
- 数值集合不同 → 新值覆盖旧值：保留旧 id / createdAt，正文与 kind 用新的，历史修正一并清掉；
- 存量用 `consolidate` 的第二遍扫描：同一句式只留最新数值，dry-run 同样先出报告。

**真机立刻抓到一个边界**：抽取器把修正写成「单票仓位上限为 10%（原 20% 已下调）」——
旧值和变更说明一起进了正文，模板比较失败，两条仍然并存。补两步：

- `stripAnnotations`：去掉括号/句末的「原…/之前…」变更说明；存储正文也不保留（只存当前值）；
- `canonicalForSupersede`：`不超过 / 不高于 / 上限为 / 上限是` 统一成「上限」——
  同一句约束的常见写法要能对上；
- 抽取提示词同步要求：只写当前值，不写「原 X%」「已改为」「从…下调到…」。

测试覆盖：数值修正覆盖（沿用旧 id、只剩 10%）、周期 1–3 → 3–6、不同主语不覆盖、事实不覆盖、
带变更说明的修正、措辞不同（不超过 / 上限为）、存量 dry-run/apply。`mvn verify` 1578 → 1584。

一个顺带发现：`decimalPointsAreSignificant` 原来断言"1.5% 与 15% 是两条"；现在语义是"改目标"，
覆盖为 15% —— 测试同步改成"第二次不能被当成字面重复丢掉"（旧的小数点 bug 仍被钉住）。

### 12. 动作接地：声称做过的操作，本轮工具有没有记录

真实会话里抓到 **4 次**：模型声称「已写入 id m-xxx」「写入失败（工具内部错误）」
「清掉两条冲突记忆」，而那一轮**没有任何工具调用**。用户会据此相信数据变了，
实际是回合末的 extractor / supersede 在别处写入 —— 模型既没看到结果，也没拿到 id。
`NumberGrounding` 只校验数字，管不到这类"动作声明"。

`harness/guard/ActionGrounding` 做三件很窄的事：

1. **记忆 ID**：正文里的 `m-xxxxxxxx` 必须在本轮工具结果里出现过；
2. **工具失败声明**：说"工具失败 / 内部错误"时，本轮必须真的有失败的工具调用或失败结果；
3. **删除记忆声明**：说"清掉 / 已删除…记忆"时，本轮必须有成功的 `memory_forget`。

三条刻意不做：

- **单独的"已记住"不判假**：回合末 extractor 可能真的写了，只是模型没看到 id；
  只有它声称了具体 id 才校验 id；
- **不重试、不改写**：只加脚注 + `action_warn` 事件（和数字接地同一套原则，不算进展信号）；
- **不覆盖所有副作用**：自选 / 定时任务 / 报告 / 画像的动作映射放后续版本。

验收：4 条真实记录直接写成回归用例（假 id、假工具失败、"清掉两条记忆"），
另加正例（工具结果里有 id、有成功 forget、真失败不误报、单独"已记住"不误报）与
`TurnExecution` 集成（脚注 + `action_warn`）。`mvn verify` 1584 → 1591。

### 13. 动作接地第二版：自选 / 定时任务 / 报告

第二版把三类副作用声明也映射到工具名：

| 声明 | 必须成功的工具 |
|---|---|
| 加入 / 移除自选 | `add_to_watchlist` / `remove_from_watchlist` |
| 创建 / 取消定时任务 | `schedule_create` / `schedule_cancel` |
| 保存报告 | `save_report` |
| 生成报告 | `write_report` 或 `save_report` |

**关键闸门**：同一分句里既有动作、又有完成态（`已 / 了 / 成功 / 完成 / 好了`）才算"声称做过"。
"建议加入自选"、"要不要创建定时任务？"、"报告已保存吗？"都不触发 —— 否则动作映射会把
每一句建议都判成"没有工具调用"，误报比漏报更快毁掉信任。

工具名以 Ability 里的声明为准（改工具名时这里要同步）；仍然只加脚注 + `action_warn`，
不重试不改写。

**真机又抓到一处误报**：模型拒绝编造时会引用「已加入自选」这句话，完成态闸门把它当成声明。
修法：匹配前先剥掉**引用**（「」/“”/""）和模型抄回来的 `>（系统校验）` 脚注；
含「没有 / 未 / 不能 / 虚假」等否定词的分句直接跳过。引用一句假话不是声称它。

测试 1591 → 1597（自选 / 定时 / 报告 / 建议问句 / 拒绝引用 / 抄回脚注）。

### 14. 动作接地第三版：画像 / 预警 / 下单

| 声明 | 必须成功的工具 |
|---|---|
| 设置 / 更新画像 | `setup_profile` |
| 设置 / 取消预警 | **没有对应工具** → 完成态声明直接提示"当前没有可执行该操作的工具" |
| 下单 / 买入 / 卖出 / 成交 | **没有交易工具** → 同理 |

下单只认**模型自己**的完成态：分句以「已…」开头、第一人称（我/我们/帮你/为你/给你）、
或「下单成功」；用户持仓描述（"你已买入的 600519…"）和条件句（"如果已买入…"）不触发。
预警同样收窄到「预警 / 价格提醒 / 到价提醒」，避免把"已设置止损位"这类建议误判。

测试 1597 → 1600（画像 / 预警无工具 / 下单 vs 用户持仓/条件句）。

### 15. 动作接地第四版：update 类动作与只读边界

| 更新声明 | 必须成功的工具 |
|---|---|
| 更新自选 | `add_to_watchlist` / `remove_from_watchlist` |
| 修改定时任务 | `schedule_cancel` **和** `schedule_create` 同时 |
| 更新报告 | `write_report` / `save_report` |
| 更新画像 | `setup_profile` |
| 更新预警 | **没有工具** → 提示当前无法执行 |

两条边界：

- **修改定时任务要求"取消旧的 + 创建新的"同时出现**（`ActionRule.requireAll`）：
  只取消或只创建都不算"修改"；
- **只读边界**：查看/查询/读取不在动作表里 —— 它们可能由注入上下文或上一轮满足，
  不能要求本轮必须有工具；反过来，写动作只认精确工具名，`list_watchlist` / `get_profile`
  这类只读工具**不会**被当成写动作的证据。

测试 1600 → 1602（update 类 / 只读不误报）。

### 16. 动作接地第五版：update 边界与删除/重置/撤单

update 类的边界补齐：

- **只读工具不能当写证据**：`get_profile` 不能支撑"已更新画像"、`schedule_list` 不能支撑
  "已修改定时任务"、`get_daily_briefing` 不能支撑"已更新报告"；
- **修改定时任务必须"取消 + 创建"同时成功**：只创建、只取消都算没改成；
- **失败结果不算成功**：`setup_profile` 返回"更新失败"时，仍提示没有成功记录；
- "调整画像"归到 `setup_profile`（之前只认 设置/更新/修改）。

删除/重置/撤单（这些都没有对话工具）：

- 已删除报告 / 已重置画像 / 已撤单 → 完成态声明直接提示"当前没有可执行该操作的工具"；
- 建议句（"建议删除报告"）不触发。

测试 1602 → 1604（update 边界 / 删除重置撤单）。

### 17. 工具结果契约 Phase 1：状态 + 子操作计数

调查发现 `ok=true/false` 把三件事混在一起：审批未执行、语义失败、批量部分成功。
部分成功的计数（"2 成功 / 1 失败"）只存在于中文文本里，守卫只能猜。

这一步只改契约和循环，**存量工具零改动**：

- `ToolResult(status, text, succeeded, failed, detail)`，状态 `OK / PARTIAL / FAILED /
  NEEDS_APPROVAL / DENIED`；`Tool.invokeResult` 默认把旧的 `invoke` 包成 `OK`；
- `ToolRegistry.invokeResult` 统一校验/异常；`invoke` 保留为 `invokeResult(...).text()`；
- `AgentLoop` 走 `invokeResult`；`ToolFinished` 事件带 status/succeeded/failed；
  `Outcome.toolRuns` 记录每次调用的结构化结果（不进模型上下文）；
- **旧 `toolFailures` 语义保留**（审批未执行仍算"未完成"），新守卫以后看 `toolRuns/status`，
  不再把审批当失败、把部分成功当全失败；
- 批量工具（refresh_data / holding_review / recompute_factors）还没迁，下一步覆盖 `invokeResult`
  返回 `PARTIAL` 即可。

测试 1604 → 1612（默认包装 / PARTIAL / FAILED / 审批状态 / 事件序列化）。

### 18. Phase 2a：9 个副作用工具显式返回状态

先落矩阵再迁代码：`docs/tool-result-status.md` 定义状态语义、逐工具规则与迁移顺序。
Phase 2a 只迁**副作用单操作**：

| 工具 | 失败分支 → `FAILED` | 成功 |
|---|---|---|
| `memory_write` | 空白正文 | 新写入 / 已存在（幂等 OK） |
| `memory_forget` | 缺 id / 未找到 | 删除成功 |
| `add/remove_from_watchlist` | codes 解析后为空 | 非空成功（多 code 部分成功留 2b） |
| `setup_profile` | 字段非法 / 无可写字段 | 更新成功（部分更新不是 PARTIAL） |
| `schedule_create` | 缺参 / cron 解析失败 / 创建失败 | 创建成功 |
| `schedule_cancel` | 缺 id / 不存在 | 取消成功 |
| `save_report` | `IOException` | 存档成功 |
| `run_cancel` | 缺参 / 格式错 / run 不存在 / 取消失败 | 取消成功 |

`write_report` 只有生成、没有失败分支，保持默认 `OK`；批量与只读工具按矩阵留 2b/2c。
测试 1612 → 1619（9 个工具的 OK/FAILED 分支）。

### 19. Phase 2b：批量工具返回 PARTIAL 和真实计数

| 工具 | 计数口径 |
|---|---|
| `refresh_data` | 按 code 成功/失败数；全成 `OK`、混合 `PARTIAL`、全败 `FAILED`；非 quote/未接入 `FAILED` |
| `holding_review` | 参与比对的票数 / 诊断失败数；无持仓 `OK` |
| `recompute_factors` | ready 因子数 / 被跳过数；已有任务在跑 `FAILED` |
| `add/remove_from_watchlist` | CN 6 位代码逐项校验；无效代码计 failed；混合 `PARTIAL`；“未在自选”是 no-op |

`ToolResult.counts(text, succeeded, failed)` 统一推导状态，避免每个工具各写一遍。
多 code 自选的文本现在分别列出“已加入 / 已在自选 / 无效代码”（移除则是
“已移除 / 未在自选 / 无效代码”），不再把无效代码也报成成功。

`DataRefreshService` 去掉 `final`，测试可替换刷新/重算结果，不触发真采集。
测试 1619 → 1623（DataOps 透传 / 自选多 code PARTIAL / counts 推导）。

### 20. Phase 2c：只读/搜索的源不可用

| 工具 | 规则 |
|---|---|
| `get_quote` | 取不到行情 → `FAILED` |
| `web_search` | 0 结果 `OK`；provider 鉴权/限流/超时 `FAILED`；未配置时新闻源成功 `OK`，兜底失败 `FAILED` |
| `web_fetch` | SSRF 拒绝 / 空正文 / 超时 / 鉴权 / 限流 / 未配置 → `FAILED` |
| `doc_search` | 0 命中 `OK`；索引读失败 / 未配置 → `FAILED` |
| `read_document` | 文件名非法 / 格式不支持 / IO 失败 → `FAILED` |
| `get_daily_briefing` | 出现“本节跳过/取不到” → `PARTIAL`（部分数据源不可用），完整 `OK` |

顺带修掉一处输出回归：`doc_search` 的证据编号被改成全角 `[E1】`，测试当场抓到，
恢复为 `[E1]`。测试 1623 → 1625（空结果 OK / provider 失败 FAILED）。

### 21. Phase 3：动作接地改吃 toolRuns/status

`TurnExecution` 不再把 `outcome.toolFailures()` 传给 `ActionGrounding`，改传
`outcome.toolRuns()`；`ActionGrounding.check(answer, transcript, List<ToolRun>)`
按逐次状态判断：

| status | 动作成功证据 | 失败声明证据 |
|---|---|---|
| `OK` | ✅（已迁工具直接信；未迁工具仍看文本） | — |
| `PARTIAL` | —（有失败子操作，不能算整体成功） | ✅（可支持“部分失败”） |
| `FAILED` | — | ✅ |
| `NEEDS_APPROVAL` / `DENIED` | — | —（审批/拒绝不是失败） |

已迁工具（2a/2b/2c 共 18 个；Phase 2d 加入 `deep_diagnosis` 后为 19 个）不再用“没有/未/失败”等字面猜；`memory_write` 幂等、
`add_to_watchlist` 重复添加这类文本不会再被误判。未迁工具保留原文本兜底，等迁移完成再删。
旧入口 `check(..., int toolFailures)` 当时保留给历史调用/测试（Phase 2d 已删除），新代码走 `toolRuns`。

测试 1625 → 1629（幂等成功 / status FAILED 不被成功文案掩盖 / 审批既非失败也非成功 /
PARTIAL 只支持部分失败）。

### 22. ActionGrounding：非动作的工具结果声明

真机上模型没调工具，却写「工具返回原文：」加一段伪造结果，前后抓到 5 次：
`未知的股票代码：abc`、`只允许公网 http/https，拒绝内网地址`、`未知的记忆 id：m-nope`、
`没有这个任务：sch-nope`、`非法的股票代码：abc`。前几类不在动作映射里，一直漏过。

新增两类校验：

- **结果框架**：`工具/调用/接口 + 返回/输出/结果/提示 + 冒号`。本轮没有工具调用就直接告警
  —— 这段话本身就声明"我刚看过工具输出"。
- **具体措辞**：股票代码查询、网页抓取（拒绝/超时分开）、搜索、记忆、定时任务、文档读取、
  数据刷新。要求对应工具的结果文本里出现同类证据；`抓取被拒绝`不能拿超时结果顶替。
  普通解释（"abc 不是合法代码"）、条件句（"如果...会返回..."）、拒绝编造（"没有调用工具..."）
  都跳过。

证据只取**本轮** `ToolRun` 对应的工具消息（未迁工具在无 status 时才走 transcript 文本兜底）。
用户看到的脚注从"以下操作/ID 没有记录"扩为"以下操作/ID/工具结果没有对应证据"。
测试 1629 → 1634（5 条真机伪造 / 结果匹配 / 拒绝与超时区分 / 解释句不误报）。

### 23. Phase 2d：deep_diagnosis 的 PARTIAL + 清理文本兜底

`deep_diagnosis` 不再默认 `OK`：

- 覆盖度按 `analystReports` 里有效报告数 / 7 计算；失败哨兵（`暂不可用`/`分析失败`等）
  短文本判废，长报告引用这些词不算。
- 单 code：完整 → 成功；1–6/7 覆盖 → 可用但整体 `PARTIAL`；`degraded`（6/7 失败）、
  0/7、异常、null → 失败。
- 多 code：全完整 `OK`；部分覆盖不足/部分失败 `PARTIAL`；全部失败 `FAILED`。
- `full` 档：提交 run 成功计成功，部分提交失败 `PARTIAL`，无 run 服务/全部失败 `FAILED`；
  “已提交”仍不等于“已完成”。
- 摘要新增“分析覆盖：N/7 位分析师有效”；降级结果明确“不构成决策建议”。

`ActionGrounding` 同步清理：`STRUCTURED_TOOLS` 加入 `deep_diagnosis`（19 个），
生产路径对已迁工具**只信 status**，不再用结果文本猜成功/失败；未迁工具保留文本兜底。
旧 `check(answer, transcript, int toolFailures)` 已删除，调用方必须传 `toolRuns`；
未迁工具保留文本兜底。
测试 1634 → 1640（覆盖不足/降级/0 覆盖/多 code 混合/deep status 不被失败文本推翻）。

### 24. ActionGrounding：补“未知的任务 id / 没有找到该记忆”

结果声明再加两个真机常见变体：

- `未知的任务 id：sch-nope` / `未知任务 id` / `没有找到该任务`：必须有
  `schedule_cancel` / `schedule_list` 的结果；`schedule_list` 空列表的
  “还没有任何定时任务”也算证据。
- `没有找到该记忆` / `没有找到这条/相关记忆` / `记忆不存在`：必须有
  `memory_forget` / `memory_search` 的结果；搜索空结果的“没有匹配”也算证据。

无工具调用或工具结果对不上时，照旧追加“本轮工具记录里没有对应证据”脚注。
测试 1640 → 1641。

### 25. ActionGrounding：web_search / web_fetch 结果声明

补齐网络工具的**正向结果声明**，不只失败：

- `来源：外部搜索`、`共 N 条`、`搜到/找到 N 条`、`改用财经新闻源`、`改用内置 Bing 搜索页`：
  必须有 `web_search` / `doc_search` / `search_news` 的来源/条数/降级标记。
- `外部搜索未配置` 归入搜索失败声明。
- `抓取成功` / `已抓取到`：必须有 `web_fetch` 成功页面标记（`[E#]`、字符数），
  失败结果里的 `抓取失败` 不能顶替。
- `抓取通道未就绪` 归入抓取失败声明；`正文可疑` / `疑似反爬` / `脚本渲染` 独立校验。
- 无工具或结果对不上时仍追加系统校验脚注。

测试 1641 → 1642；全仓 `mvn verify` 已跑（0 失败）。

### 26. Phase 4：memory 保存/检索与 schedule_create 结果声明

- `memory_write`（保存）：`已保存/写入长期记忆`、`记忆已保存` 必须有
  `已记住` / `id m-…` / “已经存在”做证据；单独的“已记住”仍不判假（extractor 可能写入）。
- `memory_search`：`匹配/找到/检索到 N 条记忆`、`没有匹配…记忆`、`没有任何长期记忆`
  必须有对应检索结果；空结果“没有匹配”也算证据。
- `schedule_create`：`已创建：…（id=sch-…）`、`下次触发`、`cron 无法解析`、
  `没有创建任何任务` 必须有创建工具结果；失败不能顶替成功声明。
- 普通“已记住这条偏好”、建议/问句继续跳过。

测试 1642 → 1643；全仓 `mvn verify` 已跑。

### 27. Phase 5：doc_search 与文件读/写结果声明

- `doc_search`：`在本地语料中找到 N 条`、`本地语料为空`、`没有命中`、`未配置：`
  必须有 `doc_search` 结果。
- 文件读取（仓库实际工具是 `read_document`，没有 `read_file`）：`已读取文件`、
  `读取成功`、`文件内容如下` 必须有 `文件：` / `字符数：` / `来源：` 结果；
  `读取失败` 归入原文档失败声明。
- 文件写入（仓库实际工具是 `save_report`，没有 `write_file`）：`报告已存档`、
  `文件已写入` 必须有存档结果；`存档失败` / `保存失败` 单独作为失败声明，
  失败结果不能顶替成功声明。

测试 1643 → 1644；全仓 `mvn verify` 已跑。

### 28. Phase 6：todo 与 shell/命令执行声明

仓库没有 todo 管理或 shell 工具，先按“无能力”处理，不伪造工具名：

- `已创建/添加/更新/完成/删除待办`、`待办已标记完成`：空工具动作规则，
  完成态声明直接提示“当前没有可执行该操作的工具”。
- `命令执行成功`、`已运行脚本`：空工具动作规则；`命令执行失败`、`命令输出`、
  `退出码`、`stdout/stderr`：空工具结果声明，直接提示本轮没有对应工具结果。
- 建议句、`已查看待办列表` 等只读声明不误报。

测试 1644 → 1645；全仓 `mvn verify` 已跑。

### 29. Phase 7：剩余工具的结果声明

补齐剩余只读/数据/回测/组合工具的**输出签名**，没有本轮对应工具时告警：

- 行情/检索：`现价/涨跌幅/成交额/PE/PB`、`匹配结果`、`近期相关新闻/暂无相关新闻`；
- 账户：`自选 N 只/自选是空的`、`投资画像（账户：/未设置投资画像`；
- 数据：`数据覆盖度：`、`任务状态：/还没有任何任务运行记录`；
- 回测：`可用策略 N 个`、`回测能力边界：`、`回测已提交/未提交`、`回测完成/失败/找不到回测`；
- 组合：`组合风险（账户：`、`持仓体检（账户：`、`体检了 N 只`；
- 报告/诊断：`每日股票简报/收盘复盘/【大盘】/本节跳过`、`报告已生成（未存档）/reportId：`、
  `最近一次诊断：`、`已结算决策：`；
- 状态：`run …（`、`没有这个 run`；投喂箱：`投喂箱里有 N 个文件/投喂箱是空的`。

测试 1645 → 1646；全仓 `mvn verify` 已跑。

### 30. Phase 8：结果声明清单与覆盖收口

- `ActionGrounding.resultClaimLabels()` 盘点全部 **38 类**结果声明，测试
  `allResultClaimsAreInventoried` 锁住标签集合，防止新增声明漏测试/漏文档。
- 补 `搜索结果` 失败/未配置/空结果、`抓取失败`、`刷新失败`、`重算失败` 的
  无工具告警与有工具结果不告警用例。
- 文档新增“结果声明清单（38 类）”分组表；每条声明统一按本轮 `ToolRun` 文本取证，
  审批/拒绝不算结果，无工具声明直接告警。

测试 1646 → 1648；全仓 `mvn verify` 已跑。

### 31. Phase 9：结果声明的边界场景

- `outcome.transcript()` 带整段会话历史，结果声明/记忆 ID 证据现在只认**本轮
  `ToolRun.toolCallId`**；上一轮调用过、本轮没调用，不能给本轮声明背书。
- 空结果文本（`""`/空白）不算“工具返回原文”，不能提供结果证据。
- 保留已有边界：审批/拒绝不是结果、PARTIAL 不能当整体成功、问句/条件/否定/引用跳过、
  历史 ID 不再当本轮 ID 证据。

测试 1648 → 1649；全仓 `mvn verify` 已跑。

### 32. Phase 10：结果声明参数化覆盖

- 新增 `@ParameterizedTest`：38 条结果声明逐条验证“无工具要告警、有对应工具结果不告警”
  （命令类没有工具，只测告警；共 38 个参数化用例）。
- 参数化测试当场抓到一个真实缺口：`无法读取 研报.pdf：…` 的“文件名在冒号前”
  没有被 `文档读取结果` 匹配；已放宽为 `无法读取 … ：`，与工具真实输出一致。
- 原有回归保留；结果声明清单与参数化用例共用同一组标签。

测试 1649 → 1687（+38 参数化调用）；全仓 `mvn verify` 已跑。

### 33. PDF 文本读取：PDFBox 实现（2026-11-12）

- 联网下载 `org.apache.pdfbox:pdfbox:2.0.37`，加进 `jujin-agent-content`，并登记
  `scripts/deps-packages.txt`（`pdfbox org.apache.pdfbox.`）。
- 新增 `PdfBoxTextExtractor`：32MB / 200 页 / 30s 上限；独立守护线程解析，超时取消；
  `PDDocument` 用临时文件内存策略；逐页输出 `--- 第 N 页 ---`；加密 PDF 明确拒绝；
  只有页码标记/空白时返回空串，交给 `DocumentExtractor` 报“需要 OCR”。
- `CapabilityWiring` 从 `UNAVAILABLE` 换绑到 PDFBox；`read_document` / `list_inbox`
  现在真正支持文本型 PDF，扫描件仍显式降级，绝不返回空正文。
- 测试：新增 PDFBox 真文件测试 5 例、`DocumentAbility` 真实 PDF 读取 1 例。
  测试 1687 → 1693；全仓 `mvn verify` 通过（0 失败）。

### 34. Phase 11：扫描件 PDF 的 OCR 降级链路

- 新增 `PdfOcrExtractor` 接缝：PDFBox 抽不到嵌入文字时调用；当前 `CapabilityWiring`
  绑定 `UNAVAILABLE` 占位（视觉模型未接入），**不假装识别**。
- `DocumentExtractor` 完整四级降级：
  1. PDFBox 抽出嵌入文字 → 成功；
  2. 无文字且 OCR 未配置 → 明确“扫描件需要 OCR/视觉模型”，失败不返回空正文；
  3. OCR 已配置但返回空 → “OCR 已执行但没有识别出文字”；
  4. OCR 抛错 → “OCR 降级失败：原因”。
- OCR 成功时把“识别可能有错字/漏行，数字请核对原页”的 `note` 带回 `read_document`。
- 测试 1693 → 1700：OCR 接缝 5 例 + 真实空白 PDF 降级 1 例 + `read_document` 扫描件链路 1 例。
  全仓 `mvn verify` 通过（0 失败）。

### 35. Phase 12：结果声明的英文/印尼语覆盖

- 新增英文与印尼语结果声明变体，复用 38 类中文标签，不增加清单数量：
  行情、网页抓取（拒绝/失败/成功）、搜索（失败/来源条数）、记忆（查询/保存/检索）、
  定时任务（查询/创建）、文档读取/文件读写成败、本地语料、命令执行。
- 工具返框架补 `Tool returned:` / `Tool output:` / `Hasil tool:` / `Tool mengembalikan:`；
  拒绝/条件/问句过滤同步补英文与印尼语。
- 证据可匹配中文工具原文（工具输出仍是中文），不要求模型翻译后再反查。
- 参数化测试新增 19 个多语言用例 + 1 个英文/印尼语框架用例。
  测试 1700 → 1720；全仓 `mvn verify` 通过（0 失败）。

### 验收

`agent.memory.inject` / `agent.memory.extract` 两个开关正交（默认都开）。
新增测试 129 条：存储 28（去重/隔离/重启/坏文件/上限/预算/注入 3/检索 5/近义合并 7/候选池 1）、提示 7（前缀稳定/上下文/未设置）、
接地 13（出处/编造/年份/日期/千分位/阈值）、工具 13（三工具/审批等级/去重/删除/实体链接 3/补漏 2）、
实体 7（唯一提法/歧义/全称/反查/不重复/空目录/种子兜底）、补漏 7（只追加/无证据不调用/关闭/失败/越界/约束闸门/非约束不调用）、
接线 9（对话背景 8 + 容器 3）、
适配器 2（换提示不换客户端 / 保住增量回调）、
抽取边界 5（本轮切片 / 已有记忆回灌 / 门槛 / 失败静默 / 字面兜底）。
全仓 `mvn verify`：1532 → 1574 条测试，0 失败；五道守卫全绿。

**真实模型冒烟**（`mvn test -Dtest=LiveChatSmokeTest -Dlive.smoke=true`，默认不跑 ——
它花钱、走网络、依赖模型听话，不进 CI 必跑集合）：data 全落 `@TempDir`，key 只从用户配置读。
2026-11-11 实测（mimo）：提示带上了当天日期与已有记忆 → 模型答出来了，并且**主动说明**
"本轮可用工具里没有写入记忆的接口，所以这两条只在本次对话生效"（工具纪律生效）；
回合末抽取沉淀 2 条：「用户单票仓位上限为账户总市值的 20%」「用户不碰 ST 股，包括 *ST、ST 及摘帽预期炒作标的」。

## 账户/云改造 3C：存储与服务显式账户（2026-11-12）

`WatchlistStore` / `PortfolioService` / `ScheduleService` 去掉 `AccountStore.current()` 依赖，
读写 API 统一显式收 `accountId`。`AutomationAbility` 的工具闭包把 `AbilityContext.accountId()`
传给定时任务接口；`ScheduleRunner` 接收 `AccountContext`；启动预热遍历所有账户采集自选，
不再只采当前账户。测试 1737 → 1740，`mvn verify` 全绿。3D（架构守卫）仍未开始。

---
## TUI 打通 + 人在环闭环（2026-11-09）

Web 前端的审批界面暂缓，先把 TUI 做成完整的客户端 —— 它同时是 HITL 的界面。

### TUI 此前根本跑不起来

`jujin-agent-cli` 的 pom 里写着「无 `<build>`：本模块当前是库，不含入口」，
于是 `mvn package` 出来的 jar 没有 `Main-Class`，而 `bin/*.sh` 正是按
`java -jar jujin-agent-cli-*.jar` 找它 —— 一跑就是 "no main manifest attribute"。
现补 shade（`Main-Class: TuiMain`，JLine 打进包，产物 1.7 MB）。

### 三块缺失让 HITL 不可能成立

| 缺口 | 现象 | 修法 |
|---|---|---|
| 客户端不知道"在等批准什么" | `turn_state` 只有 `state=AWAITING_USER` | `AgentLoop.Outcome` → `AgentTurn.Result` → `TurnRunner` → 会话事件，带出 `approvalsAsked`（工具名，去重保序） |
| 授权没有生效路径 | `ApprovalPolicy.withGrants` 零生产调用 | `ChatHandlers` 按会话构造策略：`withGrants(confirmWrites(), grants::isGranted)` |
| TUI 不认这个状态 | `TuiRenderer` 把 `turn_state` 当 NOTHING | `ask()` 直接看帧，捕获挂起态 |

### 一个刻意的闸：谁配 Approval 由客户端声明

`POST /api/chat(/async)` 的 `hitl` 字段为 `true` 才把写操作改成 ASK。
**不传 = 全放行**（保持现有 Web 行为）。理由：没有审批界面的客户端一旦被挂成
`AWAITING_USER`，就是"看起来在工作、其实永远等下去"——比放行更糟。

### 踩到并修掉的一个事件顺序坑

第一版 TUI 仍不弹确认。原因是**事件顺序**：

```
AgentLoop 结束 → 发 finished → TurnRunner 在 finally 里写 turn_state=AWAITING_USER
```

TUI 一看到 `finished` 就断开订阅，正好把挂在后面的挂起信息漏掉。
修法：**停止订阅以 `turn_state` 的终态（IDLE / AWAITING_USER）为准**，
`finished` 只作 3 秒兜底（防任何路径漏发状态事件时把界面挂死）。

这条也解释了为什么"状态与事件同源"这个设计不能只写在注释里 ——
两个事件来自不同的层，顺序不对称是天然存在的。

### 交互：允许后自动重发

用户点 y → TUI 调 `POST /api/sessions/{id}/approvals` → **自动重发原消息**（上限 2 层，
防模型反复要同一件事时无限循环）。用户心智是"点一下允许，它继续做完"，
让他再打一遍同一句话等于把审批成本转嫁回去。

### 实测（真实数据 + 真实模型）

```
> 调用 add_to_watchlist 把 600519 加入自选
⚙ add_to_watchlist   ✗ 需用户确认        ← 未执行
⏸ 需要你确认：模型要调用 add_to_watchlist（本次未执行）
允许执行 add_to_watchlist？(y/N) y
↻ 已允许，重发这一条…
⚙ add_to_watchlist   ✓ 0.0s
已把 600519（贵州茅台）加入自选，当前自选共 10 只。
```

对话（`⚙ get_quote` → 1453.00 真实行情）与 `/diag`（15 节点进度 → HOLD 67%）同样跑通。

`mvn -o verify` BUILD SUCCESS，**943 个测试**，两道架构断言均绿。

### 待办

- Web 前端审批卡片（同一套 `/approvals` 契约，已有 5 个测试钉死）
- `Sessions.main()` 是固定会话 id ⇒ **授权按会话累积、重启才清**；本地单用户可接受，
  但多用户/远程部署前必须改成按请求身份
- `/bt`（回测）尚未在 TUI 实测

## 账户/云改造 3D：清理兼容重载与架构守卫（2026-11-12）

删除 TurnRunner/AsyncTurns/TurnFactory/ApprovalGrants 中“账户从 RequestContext 现取”的
裸 sessionId 兼容重载，所有运行态入口必须显式传账户。新增反射守卫
`AccountKeyGuardTest`、源码边界守卫 `AccountBoundaryGuardTest`，并把 Handler 当前账户与
存储/服务 AccountStore 依赖检查加入 `scripts/check-retired.sh`。测试 1740 → 1744，
`mvn verify` 全绿。

---
## 消掉第二套工具循环（D1，2026-11-08）

DAG 的 `manager` 节点一直在用 `LlmClient.chatWithTools` —— 一个把"多轮循环 + 执行工具"包在 **HTTP 客户端内部**的旧形态。它与 `AgentLoop` 并存，等于同一件事有两个答案：

| 维度 | AgentLoop | chatWithTools |
|---|---|---|
| 审批 | `ApprovalPolicy` 三态 | **无**，工具无条件执行 |
| 事件 | 5 类 AgentEvent | **零**，前端只见节点级 progress=54 |
| 工具错误 | 分类回灌 | 一律 `"Error: " + msg`，无日志 |
| 停止 | `StopReason` + 取消轮询 | 无；轮数用尽静默补一句"请给 JSON" |
| 单轮工具数 | 上限 8，超出回灌 REFUSED | 无上限 |

最要命的是审批：A1 收了无人值守那半边，但**DAG 内部这条路径完全绕过审批**——即使把 `AgentTurn` 收紧，`deep_diagnosis` 里的 manager 仍然无审批调工具。

### 改动

`ResearchManager.synthesize` 改用 `AgentLoop`：

```java
var model = new LlmAgentModel(deepLlm, prompt(market));   // 保持 deep 档位
var loop  = new AgentLoop(MAX_TURNS=4, MAX_TOOL_CALLS_PER_TURN=8,
                          progressSink(ctx), TOOL_APPROVAL);
var outcome = loop.run(model, registry, ctx2);
```

- **审批**：`ApprovalPolicy.unattended(Set.of())` —— READ/NETWORK 放行、WRITE 拒绝。
  四个工具当前都不是写操作，行为不变；但**将来谁加了写工具会被拒而不是静默执行**。
- **事件**：循环 sink 把 `AgentEvent` 翻成 `DiagnosisEvent`（node=manager），
  manager 节点不再是"start 之后长时间静默"。协议换成会话事件流是 D2。
- **结构化输出**：`AgentLoop` 没有"强制 JSON"的收尾调用，所以循环结束后
  解析 `finalText` → 失败则走一次 `chatStructured` 兜底 → 再失败才 `commitError`。
  （踩坑：模型常把 JSON 包在 ```json 围栏里，不剥就等于每次都触发兜底重调。）
- **副作用声明**：三个联网工具此前全部走 `Tool` 默认的 `READ` —— 声明成只读等于告诉审批闸
  "不用管"。现按实际标成 `NETWORK`。

### 一处与计划不同的实现

原计划给这 4 个工具单独建 `ResearchAbility implements Ability`。实际读代码后放弃：
`Ability.toolsFor(AbilityContext)` 的上下文只有账户/市场/事件出口，**带不了 `code` /
`DataSession` / `FlowContext`**（`ask_analyst` 和 `deepenData` 都要）——做成 Ability
就只能是个**每请求 new 一次的有状态对象**，收益为零。改为保留请求级 `ToolRegistry`，
把 `sensitivity()` 直接声明在 Tool 上（这才是审批真正读的东西），并把那个名叫
`ability(...)` 的工厂改名为 `tool(...)`——它返回的一直是 `Tool`，旧名字本身就是误读源。

### 退场与护栏

删除 `LlmClient.chatWithTools`、`LlmClient.ToolExecutor`、`LlmClientDefault` 里的实现
（约 50 行），以及 4 个测试替身里的覆写。`check-retired.sh` 追加两条断言。

顺带修了脚本的一个漏：注释过滤正则只认 `*` 和 `//`，**单行 `/** ... */` 没被跳过** ——
断言一旦命中"只在 Javadoc 里被提到"的符号就会误报。已改为覆盖三种注释形态。

新增 `ResearchManagerLoopTest`（8 例）：工具名/顺序、副作用等级、必填参数、
审批放行与写工具拒绝、`parseJson` 三种形态（纯 JSON / 围栏 / 散文）。

### 验证

`mvn -o verify` BUILD SUCCESS，**943 个测试**；`DiagnosisPipelineAssemblyTest`
（40 节点装配 + `PipelineContract` 校验）实际执行未跳过；应用启动冒烟正常。

**未做**：真实 LLM 诊断观察（本机无 key）。这是既定验收方式的后半段，需在有 key 的环境跑一次
light 与一次 full。

## 账户/云改造 4：账户私有状态端口（2026-11-12）

新增 `WatchlistPort`、`PortfolioPort`、`SessionStorePort`、`AgentMemoryPort`，分别由
`WatchlistStore`、`PortfolioService`、`SessionStore`、`AgentMemoryStore` 本地实现；Handler
与领域消费者改为依赖端口，wiring 同时保留具体类绑定。`AutomationAbility.Schedules` 继续
作为定时任务端口。端口方法全部显式 accountId。新增 `StoragePortGuardTest`，测试
1744 → 1745，`mvn verify` 全绿。

---
## 编排只要两条路，不要第三条（2026-11-08）

这轮本来只是清理（A 批止血），但删除 `run_script` 时牵出一个架构判断，
值得单独记下来，免得下次重新讨论一遍。

### GraalJS 是什么、为什么删

它的设想是：**让模型写 JS 把已有工具串起来**，"改"落在搭接上而不是改 Java。

实际情况：`ScriptTool` 只被 `AnalysisModule` **bind 过，从未 `registerInto`** ——
所以能力目录里根本没有 `run_script`，模型从来没见过它。也就是说这条设计
从落地起就是不可达的。伴生代价是真实的：GraalJS + truffle + icu4j 约 **63 MB**
依赖（构建时要下），而且其中 35 MB 被 shade 进了成品 jar。

**但删它的真正理由不是"用不上"，而是它是同一件事的第三种表达方式：**

| 方式 | 确定性 | 可校验 | 适合 |
|---|---|---|---|
| **DAG**（`stock-diagnosis.json`，40 节点） | 完全确定 | `PipelineContract` 静态校验节点读写键 | 诊断主链路 |
| **AgentLoop**（模型直接多次调工具） | 每次不同 | 无 | 探索、取数、闲聊 |
| ~~脚本语言~~ | — | — | **不增加能力，只增加中间层** |

"串联工具"这件事，模型多调几次工具就能做，不需要一门中间语言。
中间语言换来的是：63 MB 运行时、一层沙箱逃逸面、一个不可达的工具。

### 关于「PM 决定管线」——保留 DAG 的理由

讨论中提出的方向是：既然每个 DAG 节点本质是"让某个分析师干某件事"，
那就让 PM（模型）现场决定要调哪些角色、按什么顺序。

这个判断对了一半。**节点实现确实可以由 agent 承担，但 DAG 在这套系统里
不只是编排器，它是可复现性的身份证。** 证据在代码里：

```java
// DiagnosisFreshness.logicHash()
String input = LOGIC_VERSION + "|" + dagJson + "|" + style.id() + "|" + ... + mode;
```

**诊断缓存的逻辑指纹包含 `dagJson` 的哈希** —— 系统已经把"管线长什么样"
当作逻辑身份的一部分。管线一旦由模型每次现编，这套机制失效，随之失去：

1. **12 起点平移网格协议**：所有策略改动靠"12 个起点都不输"判定，前提是同输入走同路径。
2. **改动的衡量尺**：改 prompt / 换模型 / 加分析师，现在可以固定其它变量只改一个。
3. **`PipelineContract` 的静态校验**：漏 key 会构建失败；agent 编排下退化成
   "模型少问了一句" —— 静默的质量下降。
4. **成本上界**：40 节点 + 7 分析师 + 3 轮辩论已是固定开销，再加"规划"层不再有上界。
5. **最要命的一条**：删掉 DAG，就没有东西可以拿来评估 agent 编排好不好。

所以定下的形态是**分层，不是二选一**：

- **宏观编排 = DAG**（默认路径与回归基线）
- **节点内部 = 可以是 agent**（manager / pm / trader 本来就在调 LLM，给工具是纯收益）
- **PM 动态编排 = opt-in 实验**（D 批），用 12 起点协议拿 DAG 输出当基线做对比

顺带澄清一个误判：DAG 现在真正的痛点是**接线**（加一个节点要改 4 处：JSON 节点与连边、
`plannedHandlers`、`PipelineContract`、`AnalystRegistry`，且无编译期保障），
解法是注册表/DSL，不是"把编排权交给模型"—— 后者只是把编译期能抓的错误，
推后成运行期才能发现的随机波动。

### 数字

| | 前 | 后 |
|---|---|---|
| 成品 jar | 54.2 MB | **19.1 MB** |
| 模块数 | 9 | 8 |
| 测试数 | 951 | 923（删掉的 28 个测的是已删代码本身） |

### 同批的其他止血项

- **无人值守审批**：新增 `ApprovalPolicy.unattended(allowedWriteTools)` ——
  读与外发放行、写入默认拒绝、**绝不产生 ASK**（没人答复，ASK 会把这一轮永远挂住）。
  `ScheduleRunner` 经新增的 `AgentTurn.withApprovals(...)` 派生自己的实例，
  白名单只有 `save_report`。此前它复用交互式的 `permissive()` 单例，
  于是模型能在无人监督时新建定时任务 —— 一条自我放大回路。
- **`compositeFor` 别名**：`pullback` / `aigu-base` / `aigu-nhb` 曾被当成价值策略排序
  且完全不筛。改为按插件自声明的 `ScoreSlot` 分流，并加一致性测试防止两处声明漂移。
- **退场符号断言**：`ModelTier*`、`StyleMatcher`、`StyleBasedStockPicker`、`ScriptHost`、
  `run_script` 全部进 `check-retired.sh`；另加两条**依赖方向**断言
  （app 不得依赖 cli、pom 不得重新引入 graalvm）。

全 reactor `mvn -o verify` **BUILD SUCCESS**。

## 账户/云改造 5：cloud 入口与内部认证（2026-11-12）

新增 `jujin-agent-cloud` 模块与 `CloudApp` 入口：`CloudAuthFilter` 校验 BFF 内部 HS256 JWT
（aud/exp/account_id/sub，失败 401，不回落 local），`CloudAccountDirectory` 只返回当前 JWT
账户，`CloudModule` 提供 `/internal/v1/*` 别名并复用共享业务装配。`AppModule` 拆出
`SharedAppModule`，cloud 不注册本地账户过滤器。测试覆盖 JWT/filter/目录/入口启动，测试
1745 → 1756，`mvn verify` 全绿。Postgres/对象存储适配器仍待替换端口绑定。

---
## 核实：四张"空表"到底谁需要（2026-11-07）

YG 追问"诊断是看当下的，选股评分还需要两融/资金流么"。核实结果**推翻了我上一轮的建议**。

### 事实一：评分完全不需要

| 因子 | 依赖表 | 各策略权重 |
|---|---|---|
| `MARGIN_NET_BUY` / `MARGIN_BAL_RATIO` | margin | Value/Momentum 均 **0.0**，aigu/pullback 未出现 |
| `PE_PCTL` | valuation | **0.0** |
| `EXPECT_PEG` / `EXPECT_REVISION` | consensus | **0.0** |
| 资金流 | —— | **连因子都没有** |

### 事实二：诊断也不需要（走在线）

我上一轮写"游资分析师靠 margin/fundflow 缓存表"是**错的**。真实路径：

```
LocalDataStore.query(spec)
  → 持久缓存未命中
  → dataFeed.collect(...)         ← 在线
       └ MarginAdapter / FundFlowAdapter
```

`AnalystHotMoney` 从不读那两张表。真跑一次诊断（000858 → SELL 70%），
新加的兜底日志**一次都没触发**，正好反证了这一点。

### 结论

`event.db` / `snapshot.db` 空着**不影响任何现有功能**：
评分不用（权重 0）、诊断不用（在线取）、回测不用（只吃因子）。
它们唯一的价值是**离线/复盘/缓存** —— 也是当初设计它们的初衷。
"表空着不好"不是补数据的理由。

### 保留的最后一道兜底

`AnalystHotMoney` 增加在线兜底：`DataFeed` 彻底取不到时直接调
`FundFlowClient` / `MarginClient`。它**正常情况永不触发**，触发时打一条
`[hot-money] 缓存缺…已用在线兜底` —— 那条日志是"DataFeed 挂了"的信号。

测试：`HotMoneyOnlineFallbackTest` 2 例（无客户端不抛、在线内容不得含 `null%`）。

## 账户/云改造 6：cloud Postgres 端口实现（2026-11-12）

`jujin-agent-cloud` 增加 `CloudDatabase`（连接池 + `db/schema/cloud` 迁移）和 PostgreSQL 端口
实现：Watchlist、Portfolio、Memory、Session。cloud 以 `.primary()` 覆盖本地端口绑定，业务逻辑
仍复用现有 store/service；本地 profile 绑定不变。H2 PostgreSQL 模式测试迁移与端口契约，
测试 1756 → 1760，`mvn verify` 全绿。诊断/调度/账户目录等仍为本地实现。

---
## 把故障变成防呆（2026-11-07）

YG 的判断："即使发现和基准不一样也做不了什么，确保现在做的都对才是最重要的。"
所以停止了对旧基线的拟合式对比，改为**把今天四个故障固化成断言**。

### 新增 `ReadPathGuardsTest`（3 例）

| 断言 | 防的是什么 |
|---|---|
| `earliestDate` 必须走库、且非空 | 迁移后仍在读旧 `.bin` → 恒空 → 预计算把全市场滤掉（实测写 0 行） |
| `MarketDailyStore` 缺 `QuoteBars` 时**抛异常** | 原来是 NPE → catch 成空 Map → 回测报"缺少快照数据"，而库里 588 万行都在 |
| 带 `QuoteBars` 的构造能读到合成行 | 正向路径也要有断言，否则"防呆"变成"只禁止" |

`loadDay` 里加了显式守卫：`barsStore == null` 直接抛 `IllegalStateException`
并说明"只传 Database 的旧构造只能写、不能读"。

### 新增 `FundamentalsSubmitAllTest`（2 例）

| 断言 | 防的是什么 |
|---|---|
| 输入 300 只，**提交 300 只且全部真正执行** | 旧实现超过并发上限就 `return` → 5,561 只只采前 500 |
| 在飞峰值 ≤ 12（配置 8） | 背压加在"spawn 完即返回"的外层 → 信号量管不到真实请求，500 并发被软测流成"返回空" |

为此把提交循环抽成 `submitAll(codes, work)`（可测），信号量包住**同步执行体**。

### 一条纪律

> **同一个坑出现第二次，就必须变成测试。**
> 今天"异常被 debug 吞掉"出现了三次（`loadDay` / `AdjFactorStore` / 基本面采集），
> 三次都是"数据在、读不到、日志干净"。这类失败不能靠人肉复盘，只能靠断言。

全 reactor `mvn -o test` **BUILD SUCCESS**。

## 账户/云改造 7：诊断/调度/账户/画像端口化（2026-11-12）

新增 `UserProfilePort`、`ScheduleStorePort`、`DiagnosisStorePort`，并复用已有
`AccountDirectoryPort`；本地 AccountStore/UserProfileStore/ScheduleStore/DiagnosisStore 实现端口，
cloud 用 Postgres 实现（`cloud_account`/`cloud_user_profile`/`cloud_schedule*`/`cloud_diagnosis`）
以 `.primary()` 覆盖。Handler 与调度/画像消费者改依赖端口。测试 1760 → 1763，`mvn verify` 全绿。

---
## 退市/长停股清理 + 指数数据修正（2026-11-07）

YG 决定："退市/长停的直接清理掉了，存储没有意义。"

### 工具：`PurgeDelisted`

判定 = **最后交易日早于今天 − N 天**（默认 180），不按"有没有复权因子"判 ——
复权因子缺失可能是采集问题，而"半年没有一根 K 线"是市场事实。

清理范围：五个库里所有带 `code` 列的表 + 名录 `market/stocks.jsonl`（先备份 `.bak`），
`--dry-run` 先看清单，`--vacuum` 回收空间，`--keep-roster` 只清数据不清名录。

### 执行结果

| 项 | 结果 |
|---|---|
| 命中 | **238 只**（最后交易最早 2015-12-07） |
| 删除 | **554,975 行**：bars 395,541 · daily_universe 77,910 · precomputed_factors 81,286 · consensus 238 |
| 名录 | 5,562 → **5,324** 只 |
| VACUUM | quote 1.3G → **1.1G** · factor 17G → **16G** · fundamental 28M → **23M** |

**17G 的大头不是脏数据**：5,412 只 × 1,172 天 × `factors_json(TEXT)` ≈ 每行 2.9KB，
清理只腾出 1G。真要瘦身得动 schema（列存/BLOB），不是删退市股。

### 顺带修掉：指数日线的 53 根 OHLC 不自洽

导入指数历史后 L0 报 `行情: OHLC 关系 = 53`。根因是**上游指数日线本身**不自洽
（`open 2261.993 > high 2261.99`；2015-03-27 那根 open/close 跌破 low），
不是我们复权导致 —— 顺带纠了一个误解：腾讯接口**必须**带 `qfq` 参数位（不带报
`bad params`），但返回的 `day` 数组是原始值，复权的是 `qfqday`。

修法：导入时做**包络修正** `high = max(high, open, close)`、`low = min(...)` ——
收盘价决定收益必须保留，让高低点包住开收即可，不编造价格。L0 随后 11/11 全绿。

### 清理后复验：结果完全一致

清理前后各跑一次 momentum 2022-10-01 → 2026-10-16：

| 指标 | 清理前 | 清理后 |
|---|---|---|
| 总收益 | +77.35% | **+77.35%** |
| 基准 | +21.12% | +21.12% |
| 夏普 | 0.61 | 0.61 |
| 回撤 | 28.5% | 28.5% |
| 交易 | 149 笔 | 149 笔 |

**一模一样** —— 说明这 238 只本来就因为 `tradeable=false`（180 天无成交）不参与交易。
清理是纯存储/统计层面的收益，不改结论。

### 一个必须知道的代价

清理退市股会给回测引入**生存者偏差**：那些股票在退市前是可交易的。
本次清理 238/5,562（4.3%），且全部为 180 天以上无交易 —— 对近年回测影响有限，
但跨十年的长周期回测会系统性偏乐观。这条写进工具 javadoc，不留口头约定。

## 账户/云改造 8：归因账本端口化 + 调度共享账户目录（2026-11-12）

新增 `AccountDatabasePort` 与 `AttributionStorePort`；`AttributionStore` 可运行在本地 SQLite
或 cloud Postgres 共享账户库（`db/schema/cloud-account/`）。去掉 SQLite 专用
`INSERT OR REPLACE`，统一走 dialect upsert。`ScheduleLoop` 改依赖 `AccountDirectoryPort`，
cloud 从共享账户目录枚举；请求内仍只返回当前租户。测试 1763，`mvn verify` 全绿。
H2 不支持 ON CONFLICT，归因 upsert 仍需要真实 PostgreSQL 集成测试。

---
## 心法库：反省沉淀成规则（2026-11-07）

前面几步给了"角色有多少次判断错、在什么情境下错"。这一步把它变成**能进 prompt 的规则**。

### 结构

`playbook_entry`（账户库），状态机**只允许单向推进**：

```
candidate ──verify(时间外检验)──► verified ──activate──► active ──retire──► retired
    └────────verify(不通过)─────► rejected（保留，避免重复提同一假设）
```

只有 `active` 会进 prompt。每条必须带 `evidence_samples / evidence_hits / case_ids` ——
单次反省、单个案例一律进不了心法库，那是自我叙事，不是经验。

### 两道闸（这是设计的重点）

| 闸 | 做法 | 防什么 |
|---|---|---|
| **生成闸** | 样本 ≥8 且命中率 ≤35% 才生成候选 | 小样本噪声被当规律 |
| **时间外检验** | 按日期前 70% / 后 30%，要求后段命中率也 ≤45% | 只在早期成立的"过拟合历史片段" |

**时间外检验当场抓到一个真的过拟合**：

```
market@low BEARISH  总体 11 例 27%（看着很糟）
  → 后段 6 例命中 3（50%）→ 不通过（只在早期成立）
sentiment@down BULLISH  总体 9 例 11%
  → 后段 9 例命中 3（33%）→ 通过
```

同一个"命中率很低"的数字，一个有资格改心法，一个没有。

### 生成的 6 条候选（自动、带证据）

| id | 证据 |
|---|---|
| pb:sentiment_down:BULLISH | 9 例 11%，平均 -11.38% |
| pb:market_low:BEARISH | 11 例 27%，平均 -0.10% |
| pb:sentiment_mid:BULLISH | 13 例 31%，平均 -7.69% |
| pb:news_mid:BULLISH | 9 例 33%，平均 -8.63% |
| pb:news_high:BULLISH | 12 例 33%，平均 -5.85% |
| pb:hot_money_high:BULLISH | 10 例 30%，平均 -4.34% |

### 已生效的一条（v2）

```
sentiment@down BULLISH
  finding: 9 例命中 1（11%），该组平均收益 -11.38%
  rule: 「down」情境下的看多信号降权：要求价格止跌（如收盘站回 5 日线）
        或情绪拐点被价格确认后再采信，不单独作为加仓理由。
  验证: 后段 9 例命中 3（33%），门槛 ≤45% → 通过
```

### 注入位置：context，不是 system prompt

system prompt 是**岗位说明**（你是谁、输出什么 schema），心法是**近期经验**（这条情况下别太信）。
混在一起会让角色慢慢漂移 —— 与"允许进化的是判断规则，不是人格/schema"这条红线对齐。

账户取自 `KEY.ACCOUNT_ID`；`_replay` 账户（回测/历史重放）**不注入** ——
历史重放必须与当时一致，不能拿今天的经验改判历史。

### 接口

```
GET  /api/playbook?status=           列表（含 finding/rule/证据/验证记录）
POST /api/playbook/generate          从判责生成候选
POST /api/playbook/{id}/verify       时间外检验
POST /api/playbook/{id}/activate     生效（下一轮诊断起进 prompt）
POST /api/playbook/{id}/retire       撤回（心法失效必须能收回）
```

### 测试

`PlaybookGateTest` 3 例（切片名自解释、门槛常量收敛）、`ContextBucketTest` 4 例、
`RoleVerdictJudgeTest` 4 例、`LedgerBenchmarkTest` 3 例。全 reactor `BUILD SUCCESS`。

### 现在整条链是通的

```
诊断 → role_verdict（立场）
     → 回填（真实日线 T+20）→ direction_hit + score + 情境快照
     → 统计（按角色×情境）→ 生成候选（带证据）
     → 时间外检验（防过拟合）→ active → 进分析师 context
```

**下一步该做的**：真回放闸（不是统计闸）。现在验证是"历史上成立"，还没验证"改了下一次会更好" ——
那需要单节点回放：拿历史某日的分析师输入重跑一次，对比改前改后的输出。

## 账户/云改造 9：真实 Postgres 集成测试与调度租约（2026-11-12）

新增 env-gated `PostgresIntegrationTest`，验证真实 PG 的 `ON CONFLICT` upsert 与调度租约；
`ScheduleStorePort` 增加 owner/TTL claim、续租、过期回收，SQLite `V602` 与 cloud PG `V2`
同步加列；`ScheduleLoop` 用实例 id + 5 分钟租约认领，`ScheduleRunner` 心跳续租。
新增 `ScheduleLeaseTest`。测试 1763 → 1768（2 个真实 PG 用例本机跳过），`mvn verify` 全绿。

---
## 数据重建验收：基线复现（2026-11-06/07）

YG 要求"验证，数据基础要全面，尤其这次是重新采集的"。结论：**重建的数据合格**，
但过程中暴露出 4 个"数据在、读不到"的缺陷，其中一个直接让回测差出 145pp。

### 验收结果（momentum，2022-10-01 → 2026-10-16）

| 指标 | 文档基线 | 重建后实测 | 差 |
|---|---|---|---|
| 总收益 | +81.15% | **+77.35%** | −3.8pp |
| 基准 | +18.53% | +21.12% | +2.6pp |
| 夏普 | 0.62 | **0.61** | −0.01 |
| 最大回撤 | — | 28.5% | — |
| 交易笔数 | 150 | **149** | −1 |

复现度足够（交易数/夏普/回撤都对上了）。剩余 3.8pp 的可能来源：362 只退市股缺复权因子
（全部 180 天以上无交易，不进回测）、窗口终点 2026-10-16 的细微差别。

数据体量：`bars` 1,154 万根 / 5,475 只 · `daily_universe` 588.7 万行 / 1,172 天 ·
`fin_data` 10.37 万条 / 5,224 只 · `precomputed_factors` 589.9 万行 / 5,412 只。
L0 结构体检 11 条全绿；上游对账 5 只 × 20 根逐根全对。

### 四个缺陷（都属"数据在、系统看不到"）

| # | 现象 | 根因 |
|---|---|---|
| 1 | 预计算 30 秒"跑完"、写 0 行 | `KlineStore.earliestDate` 仍读**旧二进制文件**（已迁 SQLite）→ 恒空 → 准入判断把 5,561 只全滤掉 |
| 2 | 回测报"缺少某日快照数据"，但库里 588 万行 | DI 只给 `MarketDailyStore` 传库、**没传 `QuoteBars`** → `loadDay` NPE |
| 3 | 上面这个 NPE 查了两轮 | `loadDay` 把异常吞成 **debug** |
| 4 | 上游对账 0 只、简报量比一直走本地回退 | `web.ifzq.gtimg.cn` 已被腾讯 **WAF 拦截（501 页）**，可用的是 `ifzq.gtimg.cn`；三处代码用的是被封的 |

### 最要命的一条：指数历史只有 28 天

`bars.is_index=1` 只覆盖 2026-09-22 起（28 天），而 `market_context` 有 1,172 天 ——
意味着 2022–2026 的大盘上下文是在**没有基准指数**的情况下算出来的：
`benchmarkChange` / `timingScore` / `trendRegime` 全错 → `TimingGate` 输入全错。

同一策略同一窗口，修前 **−64.97%**，修后 **+77.35%**。

修复：`IndexKlineReimport` 原来只写旧的 `CN/index/*.bin`（迁移后没人读），
现在**同时写 `quote.db.bars`（is_index=1）**；导入后 6 个指数覆盖 1997/2004/2005/2007/2010 → 2026-11-06。

### 教训

> **"迁移完成"不等于"所有读路径都跟着改了"。**
> 二进制→SQLite 的迁移必须逐条核对**读**路径（写路径改对了照样会翻车），
> 而且每一层的失败都必须 warn 以上可见 —— 这次的 4 个坑里有 3 个被 debug 吞掉。

## 账户/云改造 10：cloud_session 逐事件表 + 行锁 seq（2026-11-12）

`cloud_session` 的整行 JSONL 改为 `cloud_session_event` 逐事件表；`nextSeq` 用
`SELECT ... FOR UPDATE` 在数据库事务内跨副本串行分配，`append` 按 seq 幂等写入。
新增 V3 迁移与旧 JSONL 启动迁移；`PostgresIntegrationTest` 增加双实例并发 append。
测试 1768 → 1769，`mvn verify` 全绿；3 个真实 PG 用例本机跳过。

---
## 角色判责的情境分片（2026-11-07）

"sentiment 看多 39.3%" 这个数**没法直接拿来改心法** —— 不知道它在什么情况下不准，
改了大概率是错的。所以给每条角色判责补上**当时的情境快照**。

### 关键约束：情境只能用 as_of 当时的数据

偷看未来一天的 K 线就能"证明"任何判断。所以情境在**回填时**用 `as_of`（含）之前的数据算：

| 列 | 含义 | 覆盖率 |
|---|---|---|
| `ctx_pos_pct` | 收盘在最近 250 日区间的位置 0–100 | **455/455** |
| `ctx_trend20` | 个股 20 日涨跌幅 | **455/455** |
| `ctx_vol20` | 个股 20 日收益率标准差 | **455/455** |
| `ctx_mkt_trend20` | 基准（沪深300）20 日涨跌幅 | **0/455**（原因见下） |

**存原始值，分档留到查询时做** —— 阈值（高位算 70 还是 75）以后一定会调，
存档位就把历史锁死了。`bucketExpr(slice)` 提供 `pos / trend / vol / mkt` 四种切面。

### 立刻拿到的东西（n≥8，按命中率升序）

| 切面 | 最差格 | 命中率 | 该组平均收益 |
|---|---|---|---|
| 20日趋势 | **sentiment@down BULLISH** | **11%**(n=9) | -11.38% |
| 20日波动 | sentiment@mid BULLISH | 22%(n=9) | -12.05% |
| 250日位置 | market@low BEARISH | 27%(n=11) | -0.10% |
| 20日趋势 | market@down BEARISH | 36%(n=11) | -1.91% |
| 20日波动 | hot_money@high BULLISH | 30%(n=10) | -4.34% |

分片之后，"情绪面不准"变成了**可执行的一句话**：

> 情绪面在**个股已下跌趋势中仍看多**时几乎必错（9 例 11% 命中，平均 -11.4%）。
> 这不是"情绪面差"，而是**它把情绪当动量用**了。

而 `market@low BEARISH 27%` 但平均收益 -0.10% —— 说明是"低位看空偏早"，
不是方向理解错。**这两个结论改心法的方式完全不同**（一个要改方向偏好，一个要改时点）。

### 为什么 `ctx_mkt_trend20` 是 0/455

指数历史只有 28 根（2026-09-22 起）。而有指数覆盖的那批决策（10 月底–11 月）**恰好都未到期**
（`notMature=17`）；已到期的 66 条都在 6–9 月，当时还没有指数数据。

→ 结论：**指数历史长度同时卡住了 alpha 和"市场状态"分片**。这是数据侧的硬约束，
不是代码问题。补指数历史（`refresh_data(kind=quote)` 的 index 分支）的优先级应该提高。

### 测试

`ContextBucketTest` 4 例：位置/趋势/波动/基准四类分桶的分界点，以及
"空值必须落 `na` 而不是 `mid`"（否则"没数据"会被当成"中位"，悄悄污染样本）。

全 reactor `mvn -o test` **BUILD SUCCESS**。

## 账户/云改造 11：cloud_session_event 月分区与归档（2026-11-12）

事件写入按月落到 `cloud_session_event_YYYYMM`，启动时把 V3 基表迁入分区；新增
`cloud_session_event_archive` 与 `archiveOldPartitions`，`CloudSessionArchiver` 按
`agent.cloud.session.retention-months`（默认 12）在启动时归档。测试 1769 → 1771，
`mvn verify` 全绿；真实 PG 用例本机跳过（4 个）。

---
## 角色级判责落库（步骤 1，方案 A）（2026-11-07）

### 为什么这是"分析师是僵尸"的根

角色观点原来只存在 `DiagnosisMemory` 的 `reportsJson` 里 —— 那是**滚动子集**
（`MEMORY_MAX_ENTRIES=50` + TTL，超限/过期就 rotate 掉）。于是"技术面分析师准不准"
永远算不出来：**出庭记录只存在易失层**。

### 做了什么

新增 `role_verdict`（账户库，主键 `(account_id, diagnosis_id, role)`，与账本同 `diagnosis_id`）：

| 时机 | 写什么 |
|---|---|
| 诊断落库 | 各角色 `stance`（归一成 BULLISH/BEARISH/NEUTRAL）+ `summary` 摘要 |
| 账本回填 | `ret_at_horizon`、`direction_hit`、`score`、`verdict`(hit/miss/inconclusive) |
| 历史导入 | 从旧记忆 `reports`（**JSON 字符串**，不是数组）补 518 条角色观点 |

**判据按你的裁决：方向为主。** bullish → ret>0；bearish → ret<0；neutral → |ret|≤3%（与 HOLD 同口径）。
`score = 0.7×方向 + 0.3×幅度`（幅度用 `min(|ret|/10%,1)` 归一，避免大牛股拉爆均值）。

### 拿到第一批角色命中率（方向判断，n≥8 才标 sufficient）

| 角色 | 立场 | 样本 | 命中率 | 该组平均收益 |
|---|---|---|---|---|
| fundamentals | BULLISH | 19 | **57.9%** | -4.38% |
| fundamentals | BEARISH | 23 | 52.2% | -2.26% |
| hot_money | BEARISH | 23 | 52.2% | -5.34% |
| hot_money | BULLISH | 14 | 50.0% | -1.46% |
| policy | BULLISH | 15 | 53.3% | -1.19% |
| news | BULLISH | 22 | **45.5%** | -5.48% |
| sentiment | BULLISH | 28 | **39.3%** | -5.94% |
| sentiment | BEARISH | 8 | **62.5%** | -13.11% |
| market | BEARISH | 17 | **29.4%** | -0.15% |

### 一个统计陷阱（当场发现）

**中性立场的命中率只有 7–22%**，看着像"所有角色都很差"。但中性判据是 `|涨跌|≤3%` ——
它衡量的是**市场平不平静**，不是角色判断准不准。那段样本期普遍跌 3%+，中性组几乎必错。

→ `RoleStats.kind` 区分 `directional` / `neutral-band`，端点说明里明写
"把中性组算进方向命中率会把统计带偏"。**两类口径不能混算。**

### 值得注意的信号（不许过度解读）

- `market` BEARISH 只有 **29.4%**（17 例）：技术面看空时市场反而涨，但该组平均收益 -0.15% 接近平盘 —— 更像"看空偏早"，不是完全错。
- `sentiment` BULLISH **39.3%**（28 例，平均 -5.94%）：情绪面看多时确实跌得多，**这是最该改的心法候选**。
- `lockup` BEARISH 3/3 命中但平均 -18.46%：样本太小（`sufficient=false`），不能当结论。

### 测试

`RoleVerdictJudgeTest` 4 例（bullish/bearish 边界、neutral 噪声带、未知立场判不了），
`LedgerBenchmarkTest` 3 例。全 reactor `BUILD SUCCESS`。

### 现在能做什么（下一步）

角色级履历已经有了数据源。剩下两件事：
1. `kind=directional` 的低命中角色 → 情境分片统计（高位/低位/震荡），才能说清"它在什么情况下不准"
2. 反思 → 心法条目（带 k 例证据 + 单节点回放闸）

## 账户/云改造 12：归档定时任务与分区裁剪（2026-11-12）

`CloudSessionArchiver` 改为启动即跑 + 每日定时（`archive-interval-minutes`，默认 1440）；
新增 `cloud_session_event_month` 映射，读取只扫会话实际出现过的月分区；归档同步清理映射。
测试 1771，`mvn verify` 全绿。

---
## 决策账本：先让它有数据（步骤 2）（2026-11-07）

目标：账本（`decision_ledger`）是"完整历史"，但只有 9 行且全未到期 —— 判责样本等于零。
先让它活起来，再谈角色级判责（步骤 1）。

### 关键发现：历史决策一直躺在旧记忆文件里

账本是 2026-11-06 才引入的。此前的诊断只写进 `~/.jujin-agent/diagnosis/memory/*.json`，
**74 条、日期从 2026-06-30 到 11-06** —— 全部早于账本，从未进过账本。

### 做了什么

| 步骤 | 内容 | 结果 |
|---|---|---|
| ① 导入 | 新增 `LedgerImport`：把旧记忆里的**决策事实**（日期/标的/风格/决策/仓位/置信度）搬进账本 | 74 条全导入（账本 9 → **83** 行） |
| ② 回填 | 跑 `POST /api/maintenance/ledger-backfill`，用**真实日线**按 horizon 重算 | `filled=66, notMature=17` |

**只导决策事实，不导旧结论** —— 旧记忆里的 `rawReturn/reflection` 是"到下次诊断就算"的口径算的
（见过 `days=1d, raw=0.0%` 就判"方向错"），那种结论不能进账本。收益一律由账本按 horizon 重算。

### 又一个静默错：**假超额收益**

回填后立刻发现 `avg_excess == avg_ret`（-2.91% vs -2.91%，完全相同）。根因：

```java
String bench = p == null ? null : p.benchmarkCode();   // 导入的旧决策没有 strategy → null
double benchRet = 0;                                    // → 基准收益当作 0
return new Outcome(ret, ret - benchRet, worst);          // → excess 恒等于 ret
```

66 条账本全出现"超额恰好等于绝对收益"。编译通过、单测通过、日志干净。

→ 修：`benchmarkFor(strategy, market)`：策略自带基准优先，**否则退到市场默认**（CN=沪深300；
HK/US 暂无指数数据则明确 null，不编基准）。修后 `ret_filled=66, excess_filled=12` ——
只有 12 条有真实超额（指数数据从 2026-09-22 才开始采），其余如实为 null。

### 拿到第一批真实数据

| 决策 | 样本 | T+20 平均收益 | 有基准 | 平均超额 |
|---|---|---|---|---|
| HOLD | 53 | **-2.91%** | 10 | +0.53% |
| SELL | 5 | **-11.35%** | 1 | -16.68% |
| OVERWEIGHT | 4 | +5.99% | 0 | — |
| BUY | 4 | -4.79% | 1 | -16.68% |

解读要点（也是下一步要处理的）：

1. **样本结构极偏**：66 条里 53 条是 HOLD —— "方向命中率 66.7%" 基本由 HOLD 的 ±3% 判定撑起来，**不能当作准确率**。
2. SELL 平均 -11.35%：看空事后确实跌了（方向对），但只有 5 条。
3. 超额样本只有 12 条：**指数历史太短（28 根）**，这是 alpha 统计的真实瓶颈。

### 顺手修掉一个"周末必红"的假失败

`KlineTopicCacheTest.isFresh_realtimeMode_comparesLatestBarDate` 用 `LocalDate.now()` 造 bar，
而 `KlineStore.sanitize` 会丢周末行 → **每逢周六日这条用例必失败**（与业务无关）。
→ 改用 `TradingCalendar.adjustToLastTradingDay(now, CN)`。

### 测试

`LedgerBenchmarkTest` 3 例（无策略 → 市场默认；HK/US 明确 null；策略自带优先），
守住"假超额"这个回归点。全 reactor `mvn -o test` **BUILD SUCCESS**。

### 步骤 1 的前置已经就位

账本现在有 83 行、66 条带收益。**但账本没有角色维度** —— 各分析师当时说了什么只在
`PastEntry.reportsJson`（滚动子集，会被 rotate 淘汰）。这就是步骤 1 要补的结构：
角色级判责落库。

## 账户/云改造 13：归档选主（2026-11-12）

新增 `cloud_archive_lease` 与 `acquireArchiveLease/releaseArchiveLease`；`CloudSessionArchiver`
每个副本启动每日定时器，但只有取得租约的副本执行归档，结束后释放。测试 1771 → 1773，
`mvn verify` 全绿；真实 PG 选主用例本机跳过。

---
## 财报全市场回填：三次「沉默的失败」（2026-11-06）

`fin_data` 从 0 → 全面回填。过程中连续踩了三个"**没有报错、但数据没进来**"的坑，
每一个都值得记下来 —— 因为它们都不是逻辑错，而是**失败不可见**。

### 坑 1：并发超过上限就"丢弃"而不是"排队"

`doRefresh` 在 `batchCount > MAX_PER_BATCH(500)` 时直接 `return`。
`refreshAll` 顺序遍历 5,561 只 → 前 500 只占满后，**后面 5,000 多只被静默跳过**。
日志一行提示都没有。

→ `refreshAll` 改成背压（到达上限就等）。

### 坑 2：背压挂在了"错误的层级"

`doRefresh` 自己 spawn 一个虚拟线程就返回，所以我在 `refreshAll` 里加的信号量
**根本管不到真实请求** —— 实际仍是 500 并发一起打上游。

上游对高并发的反应不是 429，而是**返回空结果**（软限流）。
于是 5,561 只里只有 **62 只**落库，`429=0`、`403=0`、日志干净。

→ 抽出同步的 `fetchInto(code)`，全量回填**同步执行**，信号量（并发 8）才真正生效。

### 坑 3：失败记在 debug 级别

`catch (IOException) → LOG.debug` —— 生产日志级别 INFO，等于**失败不可见**。

→ 改 warn，并加 `okCount / emptyCount / failCount`，结束时打一行汇总：
`完成：成功 N 只 · 上游无数据 M 只 · 失败 K 只`。

### 还有一层：**通道争用**

K 线补采的复权因子也走 `datacenter-web.eastmoney.com`（渠道限流 2 req/s）。
两个大任务并行时，财报线程被饿住 —— 表现为"请求在发、库里不动"。
→ 大数据量任务**串行安排**（先 K 线后财报，或反之），不要指望限流器自己公平分配。

### 实测

| 阶段 | 结果 |
|---|---|
| 并发 500（错误） | 62 只落库后停滞，429=0，日志无错 |
| 并发 8 同步（正确） | 150 秒 → 146 只；再 120 秒 → **273 只 / 5,431 行**，429=0 |
| ETA | ~1 码/秒 → 5,561 只约 **1.5 小时** |

### 教训

> **"没有数据"和"没有报错"是两件事。**
> 全量任务必须自带三件套：**进度计数**（成功/空/失败）、**失败可见**（warn 以上）、
> **并发受控在真正执行请求的那一层**。

## 账户/云改造 14：归档租约续租 + 真实 PostgreSQL 验证（2026-11-12）

归档选主租约增加独立续租线程，归档超过 30 分钟也不会被抢占；引入 PostgreSQL JDBC 驱动，
在本机 PostgreSQL 18.6 / jujin8 上真实跑通 5 个集成用例（归因 ON CONFLICT upsert、会话并发
seq、月分区归档、调度租约、归档选主）。同时修复 Freeway Database 事务期间拒绝跨线程借连接
导致的 cloud 并发失败：cloud 写入改为单语句原子操作，不再开共享 Database 事务。
默认 mvn verify 1773 测试全绿（5 个 PG 用例需 DSN 才执行）。

---

## TUI M1：终端操作台（2026-11-06）

### 刻意简单

不做备用屏、不做滚动区、不做固定输入框。原因：**输入只在 IDLE 出现，天然在光标处；
流式期间输入本就锁着，显示输入框反而骗人**。于是实现就是"打印 + 读一行"，与 `psql`/`node` 同构，
原生 scrollback 完整可用。

### 结构

| 文件 | 职责 |
|---|---|
| `cli/TuiRenderer` | **事件 → 屏幕行**（纯函数，可单测） |
| `cli/TuiMain` | 循环：状态栏 → JLine `readLine` → 提交 → 订阅 SSE |
| 复用 `cli/SessionEventClient` | SSE 帧解析 + 重连 + `resync` |

独立进程连本地 agent（`POST /api/chat/async` + `GET /api/sessions/{id}/events`），
**与 Web UI 共用同一后端、同一条事件流**。

### 实测（真跑出来的屏幕）

```
● 在线 · local · LLM ✓    ⏎ 发送  / 命令  Ctrl+C 中断
> 报一下今天行情覆盖多少只
⏺ 思考中…
⚙ data_coverage
   ✓ data_coverage 0.8s
行情覆盖情况：
- **quote 行情：2199 只**，累计 493.67 万根，最新 2026-11-06，落后 0 个交易日
- 另外四类数据目前是空的：财报/因子/新闻公告/估值两融…
─ 本轮 2 轮 · 1 次工具
```

### 五个真坑（都是"想当然"造成的）

| # | 现象 | 根因 |
|---|---|---|
| 1 | 正文一行都不显示 | 我以为文本在 `model_responded`，实际是**逐 token 的 `model_delta`** → 渲染器要支持 inline 续写 |
| 2 | 工具名显示 `⚙ tool ?` | 协议字段是 `tool`，我写了 `name`；`finished` 的字段是 `toolCalls/turns`，不是 `toolCount/elapsedMs` |
| 3 | "思考中"打三次 | 订阅从 `seq 0` 开始 → **重放整段历史**。→ 按 `at >= 提交时刻` 过滤 |
| 4 | 一提问就"事件流中断：null" | `SessionEventClient` 默认 8080，而 agent 在 18099 —— **没把 `--base` 传给它** |
| 5 | 一发消息就立刻返回、什么都没收 | `Options.stop` 语义是"**该停了吗**"，我传了 `streaming::get`（true = 立刻停）。应为 `() -> !streaming.get()` |

> 第 4、5 条尤其典型：**组件默认值 + 布尔语义反了**，编译和单测都发现不了，只有真连一次才暴露。

### 测试

`TuiRendererTest` 10 例，全部按**真实协议字段**写：`tool` / `model_delta` inline /
`tool_finished` 失败带原因 / 只有第 1 轮说"思考中" / `STOP`+`MODEL_DONE` 不占屏 / 未知事件静默 /
`sessionId` 解析。

全 reactor `mvn -o test` **BUILD SUCCESS**。

### 用法

```bash
java -cp "<cli 与依赖>" com.jujin.agent.cli.TuiMain --base http://127.0.0.1:8080
# 命令：/help /clear /data /sched /quit（Ctrl+D 退出；流式期间 Ctrl+C 中断）
```

### 打包入口（已做）

```bash
./bin/tui.sh                  # 一键进界面（服务没跑会自动启动）
./bin/tui.sh 9090             # 指定端口
./bin/tui.sh --no-start       # 只连接，不替你启动
```

`bin/tui.sh` 比 `bin/jujin-agent.sh tui` 更适合当入口：它会**先看运行中的实例**再决定端口。
单实例是 `jujin-agent.sh` 的既有约束（一个 PID 文件），所以"用户传新端口但旧实例在跑"时
不能盲目 `start` —— 实测那会表现为"启动超时"，而真原因是"已经在别的端口跑着"。

- `jujin-agent-app` 增加对 `jujin-agent-cli` 的依赖 → TUI 随 **uber-jar** 分发（不再手写 classpath）
- 脚本的 `tui` 子命令**不自己起服务**：agent 没跑就明确报错并提示 `start`
  （TUI 是客户端；替它拉服务会掩盖"服务没起来"这个真问题）

实测：`java -cp ~/.jujin-agent/bin/jujin-agent.jar com.jujin.agent.cli.TuiMain --base …`
→ 状态栏 → 输入 → `/quit` 正常。

### M2：抽屉结构化（已做）

| 命令 | 之前 | 现在 |
|---|---|---|
| `/sched` | 原始 JSON | 定宽表格：名称 / cron / 下次触发 / 上次 / 结果（含失败原因） |
| `/data` | 正则抠 JSON | 表格：渠道 / rate / 请求 / 429 / 403 / 均耗时，`⚠限流` `⚠风控` 标记 |
| `/brief` | 无 | 走对话让 agent 调 `get_daily_briefing`（实测 6.2s 出完整简报） |

空数据一律给**下一步**（"在对话里说「每天早上 9 点给我一份简报」即可创建"），
不给空白表头 —— 空白表格等于让人猜。

#### 两个静默错

| 现象 | 根因 |
|---|---|
| `/sched` 全部显示"未排期"，而任务其实排好了 | `nextFireAt`/`lastFiredAt` 是 **ISO 字符串**，用数字解析静默得到 0 |
| 每轮开头 `⟳ 连接重建，已补齐 0 条` | 新订阅必来一帧 `resync`，count=0 时不该占屏 |

#### 部署踩坑

`bin/jujin-agent.sh build` 判断"jar 已是最新"就跳过 —— 结果跑起来的还是旧 jar（`/sched` 仍吐 JSON）。
这类"看起来部署成功、其实没换代码"的错，**只能靠跑一次看行为**发现。

测试：`TuiPanelsTest` 5 例（ISO 时间、失败原因、空数据给下一步、429/403 分级、坏 JSON 不崩）。

### M3：诊断树 / 回测进度 / 用量（已做）

| 命令 | 实现 | 实测 |
|---|---|---|
| `/diag <代码>` | 订阅 `/api/analysis/{code}/stream`，**单行实时进度 + 结束折叠树** | full 档真跑一次：最慢 `研报综合 107.9s`；结束打 10 行分档树 + `结论：HOLD（70%）仓位 0%` |
| `/bt [策略] [起] [止]` | 提交 → 轮询 `/api/backtest/progress` → 打结果摘要 | 现状：明确报 `✗ 回测失败：缺少 2024-01-02 的预计算市场上下文数据`（因子库空） |
| `/model` | `/api/metrics/llm` → 表格 | 请求数 / tokens / 缓存命中率 / 按模型 |

#### 诊断进度为什么改成"单行 + 折叠树"

第一版逐节点打行，实测 **30 行且顺序是"完成先后"不是"进度先后"** ——
`40% 解禁分析` 排在 `22% 情绪分析` 之前（并行分支谁先返回谁先打印），结论被淹在最后一行。

现在：运行中一行 `
` 原地刷新（非 TTY 改成每 20% 一行），结束按 progress 分档折叠（10 档 → 10 行）。

#### 四个真 bug

| 现象 | 根因 |
|---|---|
| 结论始终不显示 | `decision` 在 `extra` 里，不在顶层 |
| `[最慢 0.0s]` 满屏 | 缓存回放时 start/done 同时到，1ms 级"耗时"被当成最慢 → 阈值 100ms |
| `/bt` 一提交就"未在运行" | 竞态：引擎还没置 `running=true` 就查了 → 判据改成"见过 running 之后又停" |
| `/bt` 失败原因看不见 | 原因编码在 progress 的 **`date` 字段**（`ERROR: …`），TUI 之前只读 running/currentDay |
| `/model` 解析失败 | `byModel` 的值是**数字**，用 `getObject()` 会抛 `Expected a JSON object, found a number` |

测试：`TuiDiagnosisTest` 7 例（树按进度排序而非到达顺序、同档折叠、最慢上报、缓存回放不报 0.0s、结论三元组、空诊断、实时行）+ `TuiPanelsTest` 8 例。

全 reactor `mvn -o test` **BUILD SUCCESS**。

### `/diag` 默认 light（2026-11-06 补）

默认值应该是**便宜的那个**：`/diag 600519` = light（21 节点、跳过辩论）；
要完整辩论必须显式 `/diag 600519 full`。

两次实测对比：

| 模式 | 事件节点数 | 总耗时 | 最慢节点 | 结论 |
|---|---|---|---|---|
| light | 15 | ~6 分钟 | **研报综合 120.6s** | HOLD 55% 仓位 0% |
| full | 30 | ~13 分钟 | **研报综合 107.9s** | HOLD 70% 仓位 0% |

**关键发现：砍辩论省的是节点数，不是时间。**
light 剩下的 15 个节点里，`研报综合 120.6s` + `最终决策 110.4s` 两个就占了绝大部分 ——
瓶颈在单节点的 LLM 调用，不在辩论轮数。要真提速得动这两个节点（拆解/缓存/并行），
继续砍辩论收益很小。

### TUI 全部完成（M1 + M2 + M3）

---

## 渠道限流规则化（唯一来源 + 观测）（2026-11-06）

### 之前散在三处、互不知情

| 处 | 内容 |
|---|---|
| 各客户端类 | `HttpExecutor.register(...)` 各自写一遍（6 个类） |
| `EastMoneyRateLimiter` | 另一套（1 秒串行间隔） |
| `DataCollector` | 第三套（并发 + 节流常量） |

同一个上游被三套规则叠着限 —— 改一处另两处不知道，要么过慢，要么被封。

### 现在：一张表 + 一次注册 + 观测

`ChannelPolicies`（`jujin-agent-data`）是**唯一来源**：13 个渠道的
`req/s / 超时 / 重试 / 退避` 全在一处，启动时一次注册进 `HttpExecutor`；
各客户端**不再自己注册**（那正是漂移的来源）。覆盖：`-Drate.<host 点换下划线>=<req/s>`。

`GET /api/metrics/channels` 返回「规则表 + 每 host 实际压力」：请求数 / 429 / 403 / 错误 / 平均延迟。

### 这个端点第一次跑就抓出三个真问题

| 发现 | 处理 |
|---|---|
| `ifzq.gtimg.cn` 未命中规则（我按 `web.ifzq.gtimg.cn` 配的，实际 host 没有 `web.`） | 规则改用真实 host |
| `push2his.eastmoney.com` / `finance.sina.com.cn` 未配 → 落**默认 50 req/s** | 补进表（3/s、4/s） |
| `tickflow` **61% 返回 429**，压到 4/s 仍 41% | 判定为**额度型**限流 → 2/s 且**只试 1 次**（快速失败，不在注定失败的请求上耗时间） |

还有一个"观测自己坏了"的坑：`stats()` 原来用**精确 key** 查 `SOURCE_RULES`，
而规则按**域后缀**注册 → 全都显示 `rate=-1`（"未配规则"），把真问题掩盖住。改成后缀解析。

### 纪律

> **观测先于调参**：限流数值不能拍脑袋，也不能只按"看起来合理"写 ——
> 先有 per-host 的 429/403 计数，再按实测把速率压到"不出 429"的位置。

`ChannelPoliciesTest` 5 例：每个真实上游都必须命中规则（漏配 = 默认 50/s）、
子域各自速率（东财 3/s vs 2/s）、注册幂等、tickflow 必须 ≤5/s。

全 reactor `mvn -o test` **BUILD SUCCESS**。

---

## 简报公告段：补名称 + 每只限流（2026-11-06）

YG 指出公告只有代码没有名称。修法不是"每行多查一次名称"，而是**只取一次报价、两处共用** ——
两次请求可能拿到不同快照，名称不一致比没有名称更让人困惑。

顺带发现第二个问题：近 2 日公告里 **5 条有 3 条是同一只票**（立讯），
简报要回答的是"我的票里谁有事"，不是"某一只票的全部公告" → 加 `每只最多 2 条`，总数 6。

```
【公告·近2日】 4 条
  立讯精密 002475 2026-11-06 关于公司股份回购事项的公告
  立讯精密 002475 2026-11-06 H股公告-截至2026年10月31日止月份之股份发行人的证券变动月报表
  药明康德 603259 2026-11-05 关于召开2026年第三季度业绩说明会的公告
  药明康德 603259 2026-11-04 H股公告
```

全 reactor `mvn -o test` **BUILD SUCCESS**。

---

## 简报取数改为「在线优先、本地回退」（2026-11-06）

YG 指出：**Cindy 本地没有行情数据**，所以那份简报是每次现取上游的。核对确认 ——
cindy 用 `packages/opencli-vendor`（`eastmoney/announcement`、`barchart/quote`、
腾讯行情等命令）现场抓，本地零行情库。

### jujin 的差别与修正

jujin 有本地行情库，第一版简报把**量比**挂在本地 `bars` 上 —— 这是**耦合**：
新装系统或未采到就没有这一栏，而简报本该"有网就能出"。改成：

| 字段 | 第一版 | 现在 |
|---|---|---|
| 大盘三指数 | 本地 bars（指数 amt 是量×价推算，错） | **在线报价**（显式 sh/sz 前缀） |
| 个股现价/涨跌/额/换手/市值 | 在线报价 | 在线报价（不变） |
| **量比** | 本地 bars 5 日均量 | **在线 K 线优先**，本地回退 |
| **公告** | 本地 `event.db`（空 → 恒"无新公告"） | **在线巨潮优先**，本地回退 |

**交叉验证的效果**：量比改在线后数值与本地算的**完全一致**（1.01 / 0.54 / 0.65 / 0.75 / 0.94）
—— 说明本地 `bars` 与上游同源，反过来验证了行情入库没走样。

### 又一个"上游返回搜索结果"的坑

公告标题直接展示成了 `<em>立讯精密</em>：关于…` —— 巨潮返回的是**搜索结果页数据**，
带 HTML 高亮与「公司名：」前缀。清洗后才像人写的。

### 实测产物

```
📈 **每日股票简报 · 收盘复盘** · 2026-11-06 星期五

【大盘】 上证指数 3649.18 -1.10%（成交7726.35亿）　深证成指 11175.78 -2.57%（成交8851.60亿）　创业板指 2465.23 -3.96%（成交4410.68亿）

【自选股 5 只】涨1 跌4，平均-2.14%
宁德时代 300750 254.22 -3.73%｜高269.89 低251.88｜额147.88亿｜换手1.34%｜量比1.01｜市值11763.39亿
五粮液 000858 75.34 -0.63%｜高75.71 低74.72｜额17.17亿｜换手0.59%｜量比0.54｜市值2924.40亿
贵州茅台 600519 1453.00 +0.07%｜高1457.72 低1436.00｜额62.00亿｜换手0.34%｜量比0.65｜市值18163.69亿
立讯精密 002475 50.05 -1.59%｜高50.98 低48.78｜额40.13亿｜换手1.09%｜量比0.75｜市值3875.54亿
药明康德 603259 147.00 -4.83%｜高152.85 低144.84｜额69.76亿｜换手1.90%｜量比0.94｜市值4461.31亿

【公告·近2日】 5 条
  000858 2026-11-04 关于回购公司股份进展的公告
  002475 2026-11-06 关于公司股份回购事项的公告
  603259 2026-11-05 关于召开2026年第三季度业绩说明会的公告

数据来源：腾讯实时行情 + 巨潮公告（在线取数，本地库仅作回退）· 生成于 17:46
```

与 Cindy 版结构一致（标题/大盘/自选汇总/逐只一行/公告/来源+时间）。

### 一条设计纪律

> **简报这类"对外交付物"应当在线优先**：它的正确性不依赖本地采集状态。
> 本地库的价值在**离线与历史**（回测、因子、复盘），不在"今天这一张快照"。

全 reactor `mvn -o test` **BUILD SUCCESS**。

---

## 收盘简报（固定结构产物）+ 三个真 bug（2026-11-06）

按 YG 给的 Cindy 简报做**输出规格**，实现 `get_daily_briefing`（report 能力的第三个工具）。

### 产物（实测输出）

```
📈 **每日股票简报 · 收盘复盘** · 2026-11-06 星期五

【大盘】 上证指数 3649.18 -1.10%（成交7726.35亿）　深证成指 11175.78 -2.57%（成交8851.60亿）　创业板指 2465.23 -3.96%（成交4410.68亿）

【自选股 5 只】涨1 跌4，平均-2.14%
宁德时代 300750 254.22 -3.73%｜高269.89 低251.88｜额147.88亿｜换手1.34%｜量比1.01｜市值11763.39亿
五粮液 000858 75.34 -0.63%｜高75.71 低74.72｜额17.17亿｜换手0.59%｜量比0.54｜市值2924.40亿
…
【公告·近2日】 无新公告
```

对齐 Cindy 的形状：标题带日期星期、大盘三指数（点位/涨跌/成交额）、自选股汇总行、
逐只一行（现价/涨跌/高低/额/换手/量比/市值）、公告、数据来源 + 生成时间。

### 做对的三件事

| 决定 | 理由 |
|---|---|
| **结构固定**，不让模型自由发挥 | 简报的价值在可扫读；自由文本第二天就变形 |
| **缺数据就省略该字段，填 0 会骗人** | "换手 0.00%" 与 "换手未知" 是两件事 |
| **量比自算**（当日量 ÷ 近 5 日均量） | 上游不给，自己能算且可核对 |

### 顺带抓出的四个真 bug

| # | 现象 | 根因 |
|---|---|---|
| 1 | 简报显示"茅台成交 0.01 亿" | 腾讯**报价**接口的成交额字段是**万元**（`619953` 万元 = 62 亿），而行情 K 线接口是**元** —— 同一家两个接口单位不同。修：解析处一次性 ×10000 换成元 |
| 2 | "上证指数 11.81 +1.46%" | `000001` 在**深市是平安银行**、沪市才是上证指数。`TickerNormalizer` 按首位数字推断市场 → 取到了平安银行。修：给客户端加 `fetchBySymbols()`，指数显式带 `sh/sz` 前缀 |
| 3 | 大盘段整段为空 | 简报的"最新交易日"写死查 `000001` 指数的 bar（库里没有）→ null → 大盘与公告两段全空。修：改查个股行情的 `MAX(d)`；且**缺指数时明写"本节跳过"**，而不是静默省略 |
| 4 | `news` 表报 `no column named published_at` | event 表结构改成 `(code, as_of, id, payload)` 后，`DataCoverage` 仍在查 `published_at`。修：改 `as_of` |

> 这四个都是"数据单位/符号/列名"层面的错，**编译和单测都不会报** —— 只有真跑一次、
> 且有人（这里是 agent 自己）当场核对数字，才会暴露。这也是为什么简报这种产物值得做成工具：
> 它每天被迫把数字算一遍、显示一遍。

### 未做

| 项 | 说明 |
|---|---|
| 公告段 | `event.db.announcements` 为空（公告采集未跑通），目前恒为"无新公告" |
| 复盘一句话 | 现在由模型生成（简报工具只给事实）；要不要固化成模板待定 |
| IM 投递 | 同上轮：`silentWhenIdle` + 条件已就绪，缺通道 |

---

## 定时任务的调度内核（条件/心跳/静默）（2026-11-06）

YG 指出：除了 IM 投递，其余几项不是"二期功能"，而是 **Schedule 的基础构件**。
这个判断是对的 —— 投递是外部通道，其余决定"该不该跑、跑了算不算数、跑死了谁收尸"。

### 1. 前置条件（不满足就不唤醒模型）

| 条件 | 语义 |
|---|---|
| `ALWAYS` | 无条件跑 |
| `DATA_CHANGED` | 自上次运行以来**数据指纹变了**才跑 |

判定放在**调用模型之前**（`PreCondition`），所以跳过时 token 成本为零，只记一条
`status=skipped` + `skipped_reason`。数据指纹 = 行情行数 + 最新交易日 + 因子行数 + 新闻行数
（刻意做成几条便宜查询：它要在每次到点跑一遍）。

### 2. 心跳 + 僵尸回收

| 机制 | 为什么 |
|---|---|
| 先落 `running` 行再干活 | 崩溃时库里才有痕迹；"跑完才写记录"在崩溃时什么都没留下 |
| 运行中每 30 秒续 `heartbeat_at` | 判僵尸看**心跳**而不是**时长** —— 长任务也可能是健康的 |
| 循环每轮 `reclaimZombieRuns`（默认 5 分钟无心跳） | 否则那条 schedule 永远"进行中"，用户看到永远转圈，也永远不会再触发 |
| 回收后自动重排 | 收尸不等于恢复服务，必须接着排下一次 |

### 3. 静默判定：**数据没变**，不是文本没变

第一版用"结果文本指纹"判断"有没有变化"，实测**立刻失效**：

```
同样的数据，两轮输出：
  「行情最新日期：2026-11-06（落后 0 个交易日，即已是最新交易日）」
  「行情（quote）最新的数据日期是 **2026-11-06**，落后 0 个交易日…」
```

LLM 每次措辞都不同 → 文本指纹永远不相等 → 静默永不触发。

改成用**数据指纹**判定后实测通过：

```
第一次 run → status=ok
第二次 run → status=skipped
            reason="数据自上次运行以来没有变化（bars:403990|maxd:20763|factor:0|news:0）"
```

### 4. 踩到的两个坑

| 坑 | 教训 |
|---|---|
| `CREATE TABLE IF NOT EXISTS` **不会给已有表加列** | 老 account.db 升级后第一次写入报 `no column named condition`。→ 幂等补列（`PRAGMA table_info` 自省 + `ALTER TABLE`） |
| `PreCondition` 忘了绑定 → `ScheduleLoop` 构造失败，而 catch 只打了 "Unable to construct X" | **只打最外层异常等于没打**。→ 现在把根因也打出来 |

### 已验证（真跑）

```
建 DATA_CHANGED 任务（cron 每分钟）
→ 第 1 次触发：status=ok（数据指纹首次建立）
→ 第 2 次触发：status=skipped，原因写明哪几项数据没变
→ 任务 last_data_signature 与 last_result_hash 分别记录，互不覆盖
```

测试：`ScheduleStoreTest` 12 例（CAS 认领 / 暂停不可认领 / 孤儿重排 / finish 失败也排 /
**僵尸回收只收心跳超时的** / **心跳新鲜绝不判死** / 指纹语义）+ `ScheduleSilenceTest` 3 例。

全 reactor `mvn -o test` **BUILD SUCCESS**。

### 仍未做

IM 投递（飞书/企微）—— 现在"推给你"仍是"存下来等你看"，这是最小可用的边界。

---

## 用户定时任务 MVP（"定时把股票信息发我"）（2026-11-06）

### 参照 cindy 的 `maker-scheduler` 做了什么

cindy 的定时任务不是"定时器"，是**用户/agent 可创建的一条自动化**：
`Schedule{prompt, cron, timezone, silentWhenIdle}` → 到点跑一轮 agent → `Notifier` 推到桌面/飞书/企微。
工具面里就有 `schedule_create`，所以用户说一句就有一条任务。

jujin 原来的 `ScheduledTasks` 是**基础设施调度**（采集/评分/复盘/清理，任务写死），
跟"用户要的提醒"不是一层东西。这次补的是后者。

### MVP 范围（刻意最小）

| 层 | 内容 |
|---|---|
| 存储 | `account.db` 里 `schedule` + `schedule_run`（**按账户**：提醒是某个人的） |
| 触发 | `ScheduleLoop` 每 30 秒扫一次；**CAS 认领**防重复触发；崩溃留下的"已认领未重排"由启动兜底重排 |
| 执行 | `ScheduleRunner` 到点用 `prompt` 跑**一轮完整 agent turn**（工具全可用），结果落库 |
| 工具 | `schedule_create` / `schedule_list` / `schedule_cancel`（agent 自己建、自己停） |
| HTTP | `GET/POST /api/schedules`、`DELETE /api/schedules/{id}`、`GET /api/schedules/{id}/runs` |
| cron | 抽出 `CronDelay`（`分 时 * * 周几`），**解析不了返回 -1 让调用方拒绝**，不猜时间 |

**没做的**：IM 投递（飞书/企微）、`silentWhenIdle`（无变化不打扰）、预跑钩子、run 的心跳与僵尸回收。
这些是 cindy 做得很细的地方，但它们是"二期"——先把"能按时跑、结果能查"做对。

### 实测（真跑，不是只编译过）

```
POST /api/schedules {"name":"测试晨报","cron":"* * * * *",...}
→ 已创建：测试晨报（id=sch-cb580914）下次触发：2026-11-06T08:51:59.999Z

（等 100 秒，cron 每分钟 + 循环 30 秒一扫）
GET /api/schedules
→ 上次=2026-11-06T08:52:31.868Z 状态=ok

GET /api/schedules/{id}/runs
→ 4 条运行记录，result 是完整回答文本
```

顺带暴露一个真实细节：agent 在定时任务里被问"现在几点"时回答**"我没有时钟工具"** ——
因为能力池里确实没有时间工具。这不是 bug（诚实），但说明定时任务的 prompt 里
不该依赖"当前时间"，那是系统的职责。

### 测试

`ScheduleStoreTest` 8 例，重点不是 CRUD 而是**认领语义**：
- CAS 认领：第二次必须失败（防重复触发 → 用户收到两条一样的消息 + 多花一份 LLM）
- 暂停不可认领
- **崩溃兜底**：已认领未重排的孤儿必须被重排，不能永久停摆
- finish 失败也要排下一次
- cron：正常计算 + 越界/字段不足必须返回 -1

全 reactor `mvn -o test` **BUILD SUCCESS**。

---

## 任务进度可查询（采集 60 分钟的盲区补上）（2026-11-06）

### 问题

`collect` 是 60~90 分钟的异步任务：`POST /api/scheduler/collect/run` 立刻返回 `started`，
之后**完全没有可观察性** —— 用户问"跑完了吗 / 卡在哪"，只能 grep 日志。这也解释了
我为什么能"手动触发两次"却不知道状态。

### 做了什么

| 层 | 内容 |
|---|---|
| `TaskProgress`（app/scheduler） | 任务进度登记处：running / phase（当前步名）/ completedSteps / startedAt / lastOk / lastDurationMs / lastError |
| `ScheduledTasks.step()` | 每步进入时记 phase、结束（无论成败）时步数 +1 —— "已过 12 步"比"成功 11 步"更有用 |
| `ScheduleManager.runNow` | 返回 `runId` + 提示查询地址；开始/成功/失败都写进度 |
| `GET /api/scheduler/{id}/status` | 单个任务；`/api/scheduler/status` 全部。带 `describe` 人读一行 |
| **工具 `data_update_status`** | agent 可直接回答"跑到哪一步"，不用翻日志 |

### 刻意不做：预计剩余时间

各步耗时差两个数量级（启动预热 5 秒，全市场 60 分钟+）。任何 "预计还需 X 分钟" 都是**编的** ——
而**猜错的进度比不回答更糟**（会让人以为快好了，然后干等）。

### 实测

```
POST /api/scheduler/collect/run
→ {"runId":"collect-1793954273804","status":"started",
   "note":"异步执行；用 GET /api/scheduler/collect/status 查进度"}

GET /api/scheduler/collect/status
→ {"running":true,"phase":"K-line","completedSteps":1,"elapsedSeconds":20,
   "describe":"collect 正在跑：第 1 步「K-line」已完成，已运行 20 秒"}
```

用户直接问 agent：

> 「数据采集跑到哪一步了？还要多久？」
> → "第 1 步「K-line」已完成，已运行 23 秒。**关于还要多久，我给不了可靠数字** ——
> 各步耗时差两个数量级，任何 ETA 都是编的。" 并顺带报了各库覆盖度（174 只 / 39.4 万根 / 最新 2026-11-06）

**这就是工具化的价值**：从"我不知道"变成"我能查，且知道哪些不能说"。

### 验证

全 reactor `mvn -o test` **BUILD SUCCESS**；接口与 agent 回答均实测通过。

---

## L0 守门接入运行链路 + 量单位缺陷修复（2026-11-06）

### L0 全量跑出的两个真问题

**① 成交量单位混用（数据缺陷）**

按板块看 `amt/(v×均价)`：

| 板块 | 平均倍数 | 含义 |
|---|---|---|
| 000/600/603/300/002/601/605 | 100.0 | 量以「手」计 ✓ |
| **688 科创板** | 94.4（最小 **0.98**） | **混用**：242 行是「股」 |

后果：跨板块量比/均量、任何 volume 口径因子在这些行上**错 100 倍**。

两层修：
- **写入侧归一**（根治）：用 `amt` 反推单位 —— `r≈1` → 股，÷100；`r≈100` → 保持；
  其它**不动**（宁留异常也不按猜改数）。确定性判定，不是历史 `KLineVolumeFix` 的邻域中位数启发式
- **存量修复**：242 行 `v=v/100`，复查 0 违规
- 实测：采集过程中日志直接打出 `成交量单位归一：81 根由「股」转「手」` —— 说明这条路真的在生效

**② 我自己的 L0 判据错了**

曾用"单日涨跌 >21% 即异常"，查出 34 根。但 `bars` 存**真实价**，除权日必然跳空
（000792 2021-08-10 +306% 是恢复上市首日，合法）。**该判据对未复权价不成立**，已删除。

> 教训：**判据本身也要被质疑**。一个错的判据比没有判据更糟 —— 它会产生假警报，进而让人忽略真警报。

### L0 接入运行链路

| 位置 | 行为 |
|---|---|
| `collect` 末尾（`l0 guard`） | 通过 INFO；违规 **WARN 逐项列出**，不中断采集 |
| `weeklyCollect` 末尾 | 同上 |
| 独立入口 `DataL0Check.main` | 退出码 0/1，接重建门禁/CI |

**只有一份实现**；删掉了 `scripts/check-data-l0.sh`（脚本+代码两份判据必然漂移）。

11 条判据：OHLC 关系 / 非正价格 / high<low / 未来日期 / 周末行 / 量单位 /
有量无额 / 复权非正 / 复权同日重复 / 累计因子倒退 / 板块涨跌幅越界。

### 守门自身的测试

`DataL0CheckTest` 4 例：干净数据全绿；**故意塞坏数据必须被抓到**
（OHLC 破坏、量单位错 100 倍、因子倒退）。一个从不报警的检查毫无价值。

### 实测

```
L0 ✅ 全部通过（bars 388,458 行）
```

全 reactor `mvn -o test` **BUILD SUCCESS**。

---

## 数据逻辑收口：复权因子与板块入库（2026-11-06）

不再谈 A/B，把"每一步的数据逻辑"逐条对齐。全表见 `jujin-agent-data-logic.md`。

### 这一轮补上的两块

| 数据 | 之前 | 现在 | 为什么重要 |
|---|---|---|---|
| **复权因子** | `market/kline/adj/<code>.jsonl` | `quote.db.adj_factor`（PK code+d） | 前复权价 = 真实价 × 因子/最新因子。**跨存储半更新会算出静默错误的价格**（历史"假暴跌"来源），同库是唯一能保证的边界 |
| **板块快照** | `market/sectors/*.jsonl` | `snapshot.db.sector_snapshot`（PK source+type+as_of+name） | 与派生的 `sector_heat` 同库 → "先算热度后采快照"这种顺序错误**立刻可见**，不再静默空值 |

连带修掉读侧：`SectorHeatService` 原来扫 jsonl 文件，现已改为按 `(source,type)` 查最新一天；
数据签名也从"文件名:大小:mtime"改成"行数@最新日期"。

### 端到端实测（清空库后重跑）

```
quote.bars              68,728 行
quote.adj_factor           526 行     ← 新入
snapshot.sector_snapshot    40 行     ← 新入
quote.daily_universe         0 行     （未跑预计算）
落盘文件：仅 market/stocks.jsonl（1 个，参考数据）
```

**公共数据从"5 万文件 + 2 库"变成"5 库 + 1 个名录文件"。**

### 三条跨表不变量（写进文档，可自动校验）

| 不变量 | 保障方式 |
|---|---|
| 复权一致：`bars` 与 `adj_factor` 同源同批 | 同库；因子缺失时 `adjForward` **原样返回**而不是静默改价 |
| 宇宙覆盖：标记行必须有行情 | 读取以 `bars` 为准（有标记无行情**不出现**） |
| 主键幂等：重跑不堆行 | 全表 PK + upsert（实测同日重写行数不变） |

### 还差一条（明确取舍，不是漏项）

`股票名录 stocks.jsonl` 仍是文件。它是**参考数据**（code→名称/市场/行业），不是时序；
放库的收益是"按市场/名称查"，代价是改 4 个读者。若要做，落点 `fundamental.db.stock_info`
（与"公司属性"同域）。

### 验证

全 reactor `mvn -o test` **BUILD SUCCESS**；health 200；五库表结构与本轮新增数据行数逐项核对通过。

---

## 多库改用 freeway 自带机制（NamedDatabase + DatabaseRegistry）（2026-11-06）

### 之前错在哪

分库时我自己搭了一套「池 map + 自己的迁移账本 + 自己的库名白名单」，
**与框架平行的第二套多库机制** —— 而 freeway 本来就提供：

```java
binder.contribute(NamedDatabase.class).add(new NamedDatabase("audit", db));
DatabaseRegistry registry = ...;  registry.get("audit");  registry.primary();
```

### 现在

| 层 | 之前（自建） | 现在（框架） |
|---|---|---|
| 连接池 | `PublicDatabases` 内部 `Map<String, Database>` 自建 | `DataModule` 建好后 **`contribute(NamedDatabase.class)`** |
| 路由 | 自己的 `db(name)` 查 map | **`DatabaseRegistry.get("quote")`** |
| 主库 | 特殊判断 `registry.primary()` | 同左（`fundamental` = `freeway.db.url`） |
| 建表迁移 | 自己算路径 | 仍用 `MigrationRunner`，但路径/账本收敛到一处（`_migrations_public`） |
| 关闭 | 自己 `close()` 全部 | 池归框架持有；本类只保留兜底 close |

`PublicDatabases` 从"池管理者"退化为**建表引导器**（`bootstrapAll()` + `migrate()`），
命名仍是 `registry` 的名字（`quote`/`factor`/`event`/`snapshot`）。

### 为什么保留 `_migrations_public` 而不是用框架的 `_migrations`

`fundamental.db` 同时是 **freeway 主库**（框架在 `db/migration/` 下找脚本）
和**我们的公开库**（脚本在 `db/schema/fundamental/`）。共用一张账本表时，
框架会看到我们记录的 V200 却在自己路径下找不到文件 → **启动直接失败**（实测过）。
所以公开库用自己的账本表，互不校验 —— 这是框架限制下的正确解法，不是重复造轮子。

### 运行验证

```
[db] fundamental.db 复用 freeway 主库连接池
[db] factor.db   来自 DatabaseRegistry（factor）
[db] quote.db    来自 DatabaseRegistry（quote）
[db] event.db    来自 DatabaseRegistry（event）
[db] snapshot.db 来自 DatabaseRegistry（snapshot）
```

五个库全部就位；`bars` **68,728 行 / 27 只**；health 200。
全 reactor `mvn -o test` **BUILD SUCCESS**。

### 教训

**先读框架有什么，再决定造什么。** 这轮我在 freeway 已经提供 `NamedDatabase`/
`DatabaseRegistry`/`MigrationRunner` 的情况下自建了同功能的一套，
多出来的是维护面（两套关闭逻辑、两套白名单、两套账本）。

---

## 第 4 步：`daily_chunk` 拆成 `daily_universe`（只存标记）+ 分库接线修复（2026-11-06）

### 先纠正我自己的判断

第 2 步的计划里写着「`daily_chunk` 是 `.bin` 的按日重复副本，可以删」——**这是错的**。

它不只存 OHLCV，还存**宇宙标记**：`is_st` / `tradeable`（近 365 天 ≥60 根）/
`liquid`（近 20 日均额 > 1000 万）。后两者依赖**滚动窗口**，回测逐日重算代价太高
（727 日 × 5500 只），所以当初才预计算下来。

**正确做法不是删表，而是去掉重复的那一半**：

| 数据 | 原来 | 现在 |
|---|---|---|
| OHLCV | `bars` + `daily_chunk` **各一份** | 只在 `quote.db.bars` 一份 |
| 宇宙标记 | 压进 chunk 的 BLOB | `quote.db.daily_universe(code, as_of, is_st, tradeable, liquid)` |
| 读 | 解 BLOB | `bars` ⋈ `daily_universe`（按 code 合并） |

`MarketDailyStore` 的公共方法（`upsertDailyChunk` / `getDailyChunk` /
`getDailyChunkMatrix` / `getAllChunkMatrices` / `getAllChunks`）**签名不变**，
回测与信号提供方零改动。

### 新语义（三条，都写进了测试）

| 情况 | 行为 | 为什么 |
|---|---|---|
| 没有行情 | `empty` | 不能返回 `of(空 Map)` —— 回测会以为当天全市场停牌 |
| 有行情、无标记 | 行存在，标记默认（tradeable=true） | "标记缺失" ≠ "没行情" |
| 标记覆盖 | 不新增行 | 行数由 `bars` 决定，标记只是属性 |

### 分库接线：一个必须补的缺口（回测直接崩）

分库之后 `FinDataStore` / `PrecomputedFactorStore` **还连着 freeway 主库**（`fundamental.db`），
而表已经建在 `factor.db`。症状：回测报 `no such table: precomputed_factors`。

修法：两个 store 都改成 `@Inject` 构造走 `PublicDatabases`：

```java
FinDataStore(PublicDatabases dbs)          → dbs.db(DB_FUNDAMENTAL)
PrecomputedFactorStore(PublicDatabases dbs) → dbs.db(DB_FACTOR)
```

**这是分库最容易漏的一类问题**：表建对了、路径也对了，但**连接的库没换**。
教训：分库时每一个 store 都要显式回答"我连哪个库"，不能靠"反正主库能开"。

### 验证

| 项 | 结果 |
|---|---|
| 五库表清单 | `quote: bars/adj_factor/market_context/daily_universe`；`fundamental: fin_data`；`factor: precomputed_factors/tech_indicators` |
| 迁移 | `bars` **68,728 行**；`daily_universe` 0 行（预热阶段不跑预计算） |
| `daily_chunk` | schema 中**已不存在** |
| 回测 | 不再崩在 schema 上，而是返回**明确业务提示**："请先 `POST /api/precompute/factor`" —— 这正是"没数据"该有的样子 |
| 测试 | `DailyUniverseTest` 5 例（无行情→empty · 有行情无标记 · 标记合并 · 矩阵与 Map 一致 · 范围跳过非交易日）+ 修改了 4 个既有测试的断言（BLOB 时代语义已变） |
| 全 reactor | **BUILD SUCCESS**，skip 4 |

### ⚠️ A/B 对齐没做（如实说）

回测结果一致性对齐需要 `factor.db` 有数据 —— 而现在因子为空（重建刚开始）。
**这一条必须等数据重建 + 预计算之后补**，否则等于"没验证就宣称等价"。

计划：重建完成 → 跑一次 `value` 策略 2024–2025 回测 → 与记录在案的旧结果比
（收益率 / 交易次数 / 最大回撤，容差 1e-6）。

### 未做

| 项 | 说明 |
|---|---|
| `AdjFactorStore` | 仍写 `market/kline/adj/*.jsonl` |
| `SectorCache` | 仍写 `market/sectors/*.jsonl` |
| H2 搬运 `daily_chunk` | 已从工具摘除（H2 那份只有 BLOB，没有标记列，语义迁不过来） |

---

## 第 3 步：6 个 JSONL 缓存入库（`event.db` / `snapshot.db`）（2026-11-06）

### 换掉了什么

```
market/news/<code>.jsonl          → event.db.news
market/announcements/<code>.jsonl → event.db.announcements
market/valuation/<code>.jsonl     → snapshot.db.valuation
market/margin/<code>.jsonl        → snapshot.db.margin
market/fundflow/<code>.jsonl      → snapshot.db.fundflow
market/consensus/<code>.jsonl     → snapshot.db.consensus
```

全市场 5,500 只 × 6 类 = **约 33,000 个文件 → 6 张表**。
`NewsCache` / `AnnouncementsCache` / `ValuationCache` / `MarginCache` /
`FundFlowCache` / `ConsensusCache` 的**公共方法与输出格式全部不变**，只换内部实现。

### 表结构：统一 `(code, as_of, payload)`

```sql
-- 快照类：一天一条
valuation/margin/fundflow/consensus (code, as_of, payload)  PK(code, as_of)
-- 事件类：一天可多条，id = sha1(payload) 前 16 位
news/announcements (code, as_of, id, payload)              PK(code, as_of, id)
```

**为什么用 payload 而不拆列**：这些缓存原本就是"一行 JSON，读的时候自己解析"。
拆成 40 个列要**猜每个上游字段**，猜错就是静默空值；payload 保留原语义，
只把"追加到文件"换成"upsert 到表"。换来四件事：主键去重、按日期范围查、
一条 DELETE 做保留期、没有 3.3 万个 inode。

### 三个行为改善（都是旧 JSONL 的真实毛病）

| 毛病 | 旧行为 | 现在 |
|---|---|---|
| 重复采集 | append 追加 → 读出来重复 | 主键 upsert → **覆盖** |
| 保留期 | 100MB 滚动归档，越滚越多 | `purgeBefore(cutoff)` 一条 DELETE（**250 日**，接在 cleanup 任务里） |
| 横截面查询 | 开 5,500 个文件（实际做不到） | `as_of` 索引 |

### 一个必须改的习惯（又栽在同一个坑上）

表名白名单校验写在 `try` 里 → `IllegalArgumentException` 被 `catch (RuntimeException)` 吞掉，
**非法表名静默不报错**（测试 `unknownTableRejected` 抓到的）。
改成**先校验、后进 try**：编程错误（白名单/参数）必须立刻抛，数据错误（IO/约束）才降级。

> 这是本项目第 N 次同一类问题：**宽 catch 把"用错了"和"暂时失败"混为一谈**。

### 验证

| 项 | 结果 |
|---|---|
| `quote.db.bars` | **68,728 行**（27 只 × ~2600 根）—— 端到端确认 |
| 六张缓存表 | 建表 + 绑定确认；**尚无真实数据**（新闻/估值/两融在"诊断"时按票拉取，预热阶段不采） |
| `PayloadStoreTest` | 6 例：同日幂等 · as-of 过滤与排序 · 保留期边界 · 白名单 · 聚合 latest/earliest · `dateOf` 解析 |
| 全 reactor | **BUILD SUCCESS**，skip 4 |

### 未做（下一步）

| 项 | 说明 |
|---|---|
| `SectorCache`（板块）| 仍是文件（`market/sectors/*.jsonl`，实测 29 个）。它有类型化列（source/type/name/changePct/…），要单独迁 `sector_snapshot`，不属本步「6 个」范围 |
| `daily_chunk` 删除 | 第 4 步 |
| `AdjFactorStore` | 仍写文件（`market/kline/adj/`） |
| 历史 JSONL 迁移器 | 现有数据为空所以没写；将来升级用户需要（把旧 jsonl 灌进表） |

---

## 并发模型重定义 + 数据能力工具化（2026-11-06）

### 一、并发：从「按文件并行」改成「按库并行」

原来 16,500 个 `.bin`，每个文件一把锁 → 16,500 路并发；现在五库五把锁，库内串行。

**这不是退步，是并行轴的改变**：

| 维度 | 以前 | 现在 |
|---|---|---|
| 并行单位 | 每只股票一个文件 | **每个库**（5 路：quote/fundamental/factor/event/snapshot） |
| 库内 | 多文件可并行 | 单写者（SQLite 物理约束），靠**批语句**换吞吐 |
| 实测吞吐 | — | **53,465 行/秒**（27 只 × 2600 根 = 70,200 行 / 1.31s） |
| 全市场外推 | — | ≈ 12 分钟（3712 万行） |

如果你的场景确实需要单库更高吞吐，还有一层：**按市场把 quote 拆成 `quote_cn/hk/us`** ——
这是"再加一维并行"，不是必须，等实测成为瓶颈再加。

### 二、一次真实的数据丢失事故（并发 + 事务）

| 方案 | 结果 |
|---|---|
| 手工 `BEGIN/COMMIT` | `cannot commit - no transaction is active`（连接池每次 execute 换连接） |
| `db.transaction(...)`，加写锁串行 | **200 条只剩 49 条**，且**无任何异常日志** |
| 逐条 autocommit + 写锁 | 正确（200 条） |
| **多行 `VALUES`（90 行/语句）+ 写锁** | 正确 **且** 5.3 万行/秒 |

多行语句的两处坑：
- SQLite 变量上限 **999** → 500 行 × 10 参数 = 5000，溢出。90 行/语句（900 参数）安全
- 参数名必须**真实存在于 SQL**：period/is_index 已按行展开成 `:p{i}`/`:i{i}`，
  再绑 `:period` 会报 `Unknown named parameter`

> 教训与上一轮同一条：**"写完没报错"不等于"写进去了"**。
> 这次靠并发断言（200 vs 49）和行数核对才抓到。

### 三、数据能力工具化：`dataops` 能力（3 个工具）

分库之后，"该刷哪个 / 够不够用"变成**判断**而不是**触发** —— 所以进能力池，而不是只留 HTTP 接口。

| 工具 | 作用 | 状态 |
|---|---|---|
| `data_coverage` | 五库覆盖度与新鲜度（纯读、免费、随时可问） | ✅ 实测可用 |
| `refresh_data(kind, codes?, max_age_days?)` | 按类刷新；给了 codes 只刷这几只 | ✅ quote 可用；fundamental/event/snapshot **如实返回"未接通"** |
| `recompute_factors(from?, to?)` | 重算因子，**先做就绪检查再跑** | ✅ 已接 `FactorPrecomputeService`（同步，8min） |

**工具描述里写死三条纪律**（模型靠描述决策）：
先查再刷 · 只刷需要的（分析单票别刷全市场）· 刷新幂等但费时。

**为什么不假装成功**：`refresh_data(kind=event)` 目前返回"该类未接通 + 原因"，
而不是"已刷新" —— 假装成功会让模型基于旧数据下结论，比不刷更糟。

实测（chat → 工具 → 回答）：

```
quote 行情 ✅ 2026-11-06（落后 0 个交易日）27 只 / 68728 根
fundamental / factor / event / snapshot ❌ 空
→ 模型据此回答"能看这 27 只的价格问题；回测一律无法执行（因子库空）"
```

> 这就是工具化的价值：**覆盖度从"我猜"变成"我查"**。

### 四、又一个双账本冲突（迁移表）

`_migrations` 被两套迁移器共用：freeway 主库（路径 `db/migration/`）与公开库（`db/schema/<db>/`）。
freeway 看到 V200 却在自己路径下找不到文件 → **启动直接失败**。

修法：公开库用**独立账本** `_migrations_public`。上一轮"统一到 `_migrations`"的目标
让步为"**各自独立、互不校验**"—— 因为两个迁移器的路径根不同，共用一张表必然互相打架。

### 验证

能力池 **10 个 / 27 个工具**（新增 dataops 3 个）。
全 reactor `mvn -o test` **BUILD SUCCESS**；`KlineStoreTest` 11 例（含并发不丢）；
`PublicDatabasesTest` 7 例。

---

## 第 2 步：K 线迁入 SQLite（`quote.db.bars`），二进制退役（2026-11-06）

### 换掉了什么

`market/kline/{CN,HK,US}/*.bin`（**16,500 个文件**，每股一个）→ `quote.db.bars` 一张表。

**接口没动**：`KlineStore` 的公共方法签名与原语义全部保留，8 处读者（LedgerBackfill /
PortfolioAbility / ReflectionEngine / DiagnosisFreshness / DiagnosisReplay / DataAssembler /
StrategyHealth / AppModule）零改动 —— 只换实现。

### 表设计

```sql
bars(code, period, is_index, d, o, h, l, c, v, amt)  PK(code, period, is_index, d)
idx_bars_d(is_index, period, d, code)
```

- `period`（D/W/M）/ `is_index` **进主键** —— 周/月线与指数共用一张表，
  不再靠 `.bin` 文件后缀编码语义（`_W` / `_M` / `index/` 三套隐式约定一起消失）
- `d` 用 `INTEGER epoch days`：3712 万行，每行省 6 字节 ≈ 220 MB

### 实测

| 项 | 结果 |
|---|---|
| 采集落库 | 27 只 × ~2600 根 = **68,728 行**，`quote.db` 5.9 MB |
| `.bin` 文件 | **0 个** |
| 体积外推 | 全市场 ≈ 2.3 GB（vs 二进制 1.98 GB —— 基本持平） |

### 三个必须搬过来的东西（换存储最容易漏的）

| # | 漏了会怎样 | 处理 |
|---|---|---|
| 1 | **`sanitize` 闸门**（成交量上限 / 周末 / 节假日脏数据）原本嵌在二进制写逻辑里 | 显式搬到 `upsert` 写路径最前面，**写库之前**跑 |
| 2 | **`upsert` 返回值语义**：原契约是"合并后总条数"，不是"本次写入数" | 写入后 `count()` 返回总数 —— 改成写入数会静默改变上游采集统计口径 |
| 3 | **并发写串行化**：原实现是每文件一把锁 | 换成每库一把锁（SQLite 单写者） |

### 两个事务坑（并发下静默丢数据）

- **手工 `BEGIN/COMMIT` 不行**：freeway 连接池每次 `execute` 重新借连接，
  BEGIN 与 INSERT 可能落在不同连接上 → `cannot commit - no transaction is active`
- **`db.transaction(...)` 在并发下也不行**：4 线程 200 条只剩 51 条，**且没有任何错误日志**
  → 改为逐条 autocommit（语句级原子由 `INSERT … ON CONFLICT DO UPDATE` 保证）+ 写锁

> 第二个坑最危险：**丢数据但日志干净**。是靠并发测试的断言（200 vs 51）才抓到的。

### 两个测试从"断言文件"改成"断言行为"

| 原断言 | 改后 |
|---|---|
| `appendFastPathAppendsTail`：文件字节数 `size + 3×56` | 总数 13、末根日期 07-17 |
| 周/月独立：断言 `600519_W.bin` / `600519_M.bin` 存在 | 断言周 5 条、月 3 条、**日线仍为 0**（主键 period 隔离） |

**断言实现细节的测试，在换实现时必然要改；断言行为的测试不用。** 这次正好好处兑现了一次。

### 验证

`KlineStoreTest` 11 例全绿（含并发 4×50 不丢数据、周/月/日互不污染、
成交量闸按周期放宽、CN 节假日剔除）。全 reactor `mvn -o test` **BUILD SUCCESS**。

### 遗留

- `.bin` 读写代码保留为 `*Legacy` 私有方法 + `filePath()`，只服务导入/诊断工具；
  第 4 步（删 `daily_chunk`）时一并清掉
- `AdjFactorStore` 仍写文件（`market/kline/adj/*.jsonl`），未纳入本次改造

---

## 公共数据按性质切 5 库：建表权收归 `_migrations`（2026-11-06）

### 库与文件名定稿

| 库 | 表 | 写入节奏 | 保留 |
|---|---|---|---|
| `quote.db` | `bars` / `adj_factor` / `market_context` / ~~`daily_chunk`~~ | 日频增量 | 全历史 |
| `fundamental.db` | `fin_data`（+`period_type`） | 季频 | 全历史 |
| `factor.db` | `precomputed_factors` / `tech_indicators` | 批量重算 | 全历史 |
| `event.db` | `news` / `announcements` | 事件流 | 250 日 |
| `snapshot.db` | `valuation` / `margin` / `fundflow` / `consensus` / `sector_snapshot` / `sector_heat` | 收盘一次性 | 250 日 |

**命名六条规矩**（写进 `StoragePaths` 注释）：语义变了必须换名（旧 `market.db` 装 `daily_chunk`，
新库叫 `quote.db`）· 库名精确等于内容 · 不撞表名 · 单数小写无版本号 · 名字要能回答"删了会怎样" ·
业务域词留给目录。

### 建表权唯一化（P3 落地）

**之前**：`FinDataStore` / `PrecomputedFactorStore` / `MarketDailyStore` 各自带一份 `CREATE TABLE`，
外加 freeway 的 `_migrations` —— 同一张表有两个建表者。谁先跑谁定义 schema，另一个的
`IF NOT EXISTS` 静默跳过，后续加列/加索引直接报 `no such column`（实测踩到：
`fin_data` 缺 `period_type` → `CREATE INDEX` 失败）。

**现在**：建表权**唯一归属** `db/schema/<db>/V<n>__init.sql`，走各库自己的 `_migrations`；
store 只做读写。裸 `Database` 场景（测试、搬运工具）走 `PublicDatabases.migrate(db, name)`。

### 四个实施坑（都是"多来源"引起的）

| # | 症状 | 根因 |
|---|---|---|
| 1 | 启动即失败：`Duplicate migration version: V1` | freeway 主库迁移器**递归扫描** `db/migration/`，五个子目录的 V1 撞车。→ 脚本移到 `db/schema/`，且各库分配**版本号段**（quote 1xx / fundamental 2xx / factor 3xx / event 4xx / snapshot 5xx） |
| 2 | `checksum mismatch` / `applied but file missing` | `_migrations` 按**版本号**去重；H2 搬运工具把多库脚本灌进同一物理文件 → 跨库撞版本。→ 工具不再参与版本账本，只直接执行建表语句 |
| 3 | `no such table` / `datatype mismatch` | 我把 `market_context/daily_chunk.as_of` 写成 `INTEGER epoch days`，而 store 写 ISO 日期。→ 定为：**bar 级（3712 万行）用整数省 220MB，日历级用 ISO 文本** |
| 4 | `table market_context has no column named sector_heat_json` | 新 schema 把热度迁去 `snapshot.db.sector_heat`，但 `SectorHeatService` 还在写旧列。→ 旧列暂时保留并标"第 3 步迁走" |

### 启动引导

`AgentApp` 在容器创建后调 `PublicDatabases.bootstrapAll()`，五个库一次建表到位；
`fundamental.db` **复用 freeway 主库连接池**（`freeway.db.url` 已指向它），避免同文件两个池。

### 已知缺口（显式禁用，不是静默跳过）

`H2ToSqliteMigratorTest.migratedDataIsReadableThroughProductionStores` 已 `@Disabled` 并写明原因：
H2 搬运时按 DATE 绑值、新 schema 列是 TEXT，读回不匹配。H2 已退役（3.6GB 库已删），
该工具只在历史一次性搬运时用；将来真要再搬，第一件事就是统一绑 ISO 文本。

### 验证

`PublicDatabasesTest` 7 例：五库独立 · 首次取库即建表 · 横截面索引存在 · `_migrations` 落库 ·
幂等 · 库名白名单 · 口径版本与 DDL 版本分离。

`mvn -o test` BUILD SUCCESS；`281 passed`（data 模块），全 reactor 绿；skip 4。
真实引导：五个 `.db` 全部生成，表结构与设计一致。

---

## 目录结构改为两棵树 + 一次数据丢失事故（2026-11-06）

### 结构：三根 → 两棵（YG 决定）

`$JJ_PUBLIC` 不必要，公开数据放程序根下 **`$JJ_APP/data/`**：

```
$JJ_APP/                    # 程序根（可替换；**必须可写** → 不支持 sudo 装系统目录）
├── versions/<ver>/         #   升级时整体替换
├── current -> versions/<ver>
└── data/                   #   公开数据（4.6G），与 versions/ 平级 → 升级不动它
    ├── market/  market.db  fundamentals.db

$JJ_HOME = ~/.jujin-agent   # 私有根（152M，不可重建）
├── config.json
├── accounts/<id>/{account.db, profile.json, portfolio.json, alerts.json,
│                  watchlist/, sessions/, inbox/, documents/, diagnosis/}
├── outputs/  cache/  logs/  runtime/  diagnosis/  _legacy/
```

**约束**：`$JJ_APP` 必须可写 → 明确放弃 sudo 安装到 `/Applications`、`/opt`。
要支持系统级安装时，公开数据必须搬出去。

### ⚠️ 事故：4.6G 公开数据在迁移中丢失

**事实**：迁移后 `~/Library/Application Support/jujin-agent`（三根时代的公开根）变空，
新位置只剩 4KB 空库。丢失内容：`fundamentals.db` 3.0G、`market.db` 197M、`market/` 1.4G。
**均已按"可重建"设计预期**（K 线重采 + 因子预计算），已启动重建。

**根因已查实（2026-11-06 14:02 复现确认）**：

> 我在二根化里给 `LayoutMigration.run()` 加了「自动解析旧公开根」逻辑
> （`legacyPublicRoot()` → 真实的 `~/Library/Application Support/jujin-agent`），
> **然后跑了全量测试套件**。
> `LayoutMigrationTest` 用 `@TempDir` 当 home/dataRoot，于是迁移把**线上 4.6G
> 搬进了 junit 临时目录**；JUnit 收尾删临时目录 → 数据随之消失。

**当时的症状被我看漏了**：`runIsIdempotent` 在隔离跑通过、全量跑失败
（`moved` 比预期多 —— 多的正是真实数据那批）。我把它当成"测试不隔离"给
`legacyPublic` 加了个参数就过了，**没有意识到那时数据已经被搬走**。

复现证据（用假数据跑同一条路径）：

```
result=Result[moved=2, skipped=0, failed=0, layoutReady=true]
legacy 里 fundamentals.db 还在? false      ← 源被搬空
data 里拿到? true                          ← 进了目标（测试里就是 @TempDir）
```

除根因外，另有三处结构性缺陷一并修复：

| # | 缺陷 | 后果 | 修复 |
|---|---|---|---|
| 1 | **迁移在容器创建之后执行** | store 构造器已把目标目录建成空壳、DbModule 已新建 0 字节空库 → 迁移判定"目标已存在"→ 大件数据留在旧根 | 迁移**移到 `FreewayApp.create` 之前** |
| 2 | **目标存在即跳过** | 空壳（0 文件目录 / 0 字节库）挡住真数据，且**没有一行 WARN** | "空壳 → 递归删除并用源替换"；0 字节目标同理 |
| 3 | **迁移结束只看 `moved` 计数** | `moved` 正常但一个字节都没搬也不会有人发现 | 结束打印**每个根的文件数与体积**，公开根为空而私有根有数据时打 ⚠️ |
| 4 | **库代码自行解析"真实 OS 路径"** | 任何调用方（尤其测试）都会摸到线上数据 | `legacyPublic` 改成**显式入参**；再加**硬防护**：目标根沾临时目录时，源必须也是临时目录，否则 `ERROR` 拒绝执行且不留完成标记 |

> **这才是真正的根因级修复**：危险的从来不是"迁移逻辑写错"，而是
> **库代码偷偷决定了"线上数据在哪"**。参数显式 + 临时目录硬防护，两层都堵上。

> 教训与之前那条一样：**"操作成功"不等于"结果正确"**。
> 迁移必须校验**结果状态**（体积/文件数），不能只信自己的返回值。

### 同时修掉的第四处

`moveFileIfExists` 用 `Files.move(..., ATOMIC_MOVE)`；`ATOMIC_MOVE` 在 POSIX 上**会替换目标**。
现在显式先删空壳再搬，行为可预期（不再依赖 rename 的覆盖语义）。

### 验证

`LayoutMigrationTest` 7 例，新增：
- **空壳必须被真数据替换**（空目录 + 0 字节库）
- **拒绝把真实数据根搬进临时目录**（本次事故的直接根因回归）
- 递归补搬、绝不覆盖、幂等、骨架、同卷判定
- **legacy 根改为显式入参**（原来自动读真实 OS 路径 → 测试受开发机数据影响，全量跑时才炸）

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 274 / quant 166 / script 18 / analyst 112 / abilities 136 / harness 66 /
app 45 / cli 8 = 867 passed`，0 failure，skip 3。`check-retired.sh` ✅

### 数据重建（进行中）

`POST /api/scheduler/collect/run` 已触发；实测进度 52M / 409 个 K 线文件（全市场 ~5500 只需 60~90 分钟）。
重建完成后还需 `POST /api/precompute/factor` 补因子（约 8 分钟）。

### 备份策略（写进纪律）

事故暴露的另一个问题：**出事前我把"私有 21M"备份了，但公开 4.6G 没备份** —— 因为它被定义为"可重建"。
这次证明代价是 60~90 分钟 + 依赖上游可用性。**以后改目录结构前，先给公开数据做一次 tar 快照**（哪怕可重建）。

---

## 目录结构定稿：三根（私有 / 公开 / 程序）（2026-11-06）

YG 的约束：**与用户相关的私有数据（含数据库）放用户目录的 `.jujin-agent`**。
这条约束把另外两类推了出去 —— 于是定成三个根。

### 三个根

| 根 | 环境变量 | 默认 | 内容 | 实测体积 |
|---|---|---|---|---|
| **私有** | `JJ_HOME` | `~/.jujin-agent` | config、`accounts/`、outputs、cache、logs、runtime | **152M**（去 logs 21M） |
| **公开** | `JJ_PUBLIC` | mac `~/Library/Application Support/jujin-agent`<br>linux `${XDG_DATA_HOME:-~/.local/share}/jujin-agent` | `market/`、`market.db`、`fundamentals.db` | **4.6G** |
| **程序** | `JJ_APP` | mac `~/Applications/jujin-agent`<br>linux `~/.local/opt/jujin-agent` | `versions/<ver>/` + `current` | 6.6M |

**公开根为什么不放 `~/Library/Caches`**：那里的语义是"系统可清理"，而这份数据重采要 60 分钟。

### 实施内容

| 项 | 内容 |
|---|---|
| `StoragePaths` | 三个根 + `ensureRoots()` + `publicDbFile()`；`accountDir` 从 `store/accounts/<id>` 改为 `accounts/<id>` |
| 公开库 | `fundamentals.db` / `market.db` 落到**公开根扁平位置**；URL 由 `publicDbFile()` 保证父目录存在 |
| 12 个公开 store | 构造从 `@Inject("appDir")` 改为 `@Inject("publicDir")`（每个 store 显式声明归属哪根） |
| `accounts.json` | 移到 `accounts/accounts.json` —— **状态不是配置**（原来与 `config.json` 同级，`config.json` 误删时人会以为账户也没了） |
| 画像 | `store/profiles/<id>.json` → `accounts/<id>/profile.json`（原来与 `accounts/` 平行，是"切了账户还看到上一个人"的根源） |
| `LayoutMigration` | 幂等迁移：公开数据 / 程序 / 账户 / 画像 / 旧自选 / 缓存 / 未账户化诊断；**先建目录、失败可回退、跨卷拒绝自动搬** |

### 真实迁移结果

```
moved=30,600 项  skipped=0  failed=0
迁移前：私有根 4.6G（公开数据混在里面）
迁移后：私有 152M · 公开 4.6G · 程序 6.6M
账本：1 条已回填（数据完好）· 能力 9 / 工具 24 · 健康 200
```

### 四个真 bug（都是迁移/分根过程中被暴露的）

| # | 症状 | 根因 |
|---|---|---|
| 1 | 7 个 `market/` 子目录（~700M）原地不动，**日志零警告** | `mergeDir` 对**子目录**也用了"目标存在就跳过"，从不递归进去。改成"目录存在 → 递归补搬，文件冲突才跳过" |
| 2 | 公开库读的是**空库** | 库路径写成 `PUBLIC/store/fundamentals.db`（沿用了 `store/` 前缀），而迁移把文件搬到了 `PUBLIC/fundamentals.db` → 两个位置，一个 3.0G 一个 4KB |
| 3 | `SQLITE_CANTOPEN / Failed to warm up connection pool` | 公开根目录不存在；sqlite 不建父目录，错误信息完全看不出原因 |
| 4 | 首次设置画像保存失败（静默） | `accounts/<id>/` 目录不存在时 `writeString` 失败被 catch 吞掉 |

> 第 3、4 条是同一类：**"父目录不存在"在 sqlite/文件写入里的报错都不指名原因**。
> 这是本项目第三次踩（账户库 → 公开库 → 画像），所以 `ensureRoots()` 成了启动第一步。

### 残留处理：不删，收进 `_legacy/`

迁移后私有根还留着旧 `store/` `market/` `accounts.json`。核对发现**部分残留文件比新位置更大**
（如 `stocks.jsonl` 544K vs 292K）—— 不删，移入 `_legacy/`（2.3M）并已有 `/tmp` 备份。

**纪律：迁移只搬不改，可疑残留一律留痕，不"看起来整齐就删"。**

### 验证

`LayoutMigrationTest` 6 例（公开/私自分流 · **绝不覆盖** · 幂等 · 骨架建立 ·
**空壳目录递归补搬（真实事故回归）** · 同卷判定）。
`AccountStoreTest` / `SessionStoreTest` / `ProfileAbilityTest` 的路径断言与 mkdir 同步更新。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 272 / quant 166 / script 18 / analyst 112 / abilities 136 / harness 66 /
app 45 / cli 8 = 865 passed`，0 failure，skip 3。`check-retired.sh` ✅

### 未做

- `bin/`（5 个启停脚本，760K）仍在私有根 —— 它是"程序"却写在数据目录里；
  出包形态定稿时一并挪到 `$JJ_APP/bin`
- `store/accounts` 旧库（7 行）留在 `_legacy/`，等确认无用后由你删
- 三根在**容器装配**里仍是"读环境变量后静态求值"，多实例需 `JJ_HOME` 不同进程（不支持同进程多根）

---

## 记忆口径失效：staleness（2026-11-06）

借 cindy `project-context` 的 `stale` 思路，**但判据与存储方式都换了**。

### 判据换掉：不是 git commit，是"让历史收益失去可比性的口径"

cindy 用 `last_synced_commit`（代码变了 → 知识过期）。jujin 的对应物是：

| 口径输入 | 为什么改了就不可比 |
|---|---|
| **结算语义版本**（手动 `SETTLEMENT_VERSION`） | 收益/超额怎么算（复权/基准/费用）变了 |
| **风格画像**（持仓周期 / 单票上限 / 止损容忍） | 同一只票在"风格已改"的今天，旧判断的成立条件不在了 |

真实指纹示例：

```
value    → v1|value|h=中长期(6个月-3年)|pos=15|sl=20
momentum → v1|momentum|h=短期(1天-2周)|pos=30|sl=8
```

### 存储方式换掉：**存指纹，读取时判断**（不存 stale 布尔）

cindy 必须存 `stale`，因为知识文件由 CI 生成、写时刻就是判断时刻。
jujin **没有任何写入时刻能知道"将来会不会改口径"**，所以存的是**当时的指纹**，
`entry.caliber != current(style)` 即为失效。

好处：
- 改口径后**立刻**全部生效，不需要迁移脚本改写历史文件
- 不会出现"标了 stale 但口径又改回来"的脏状态（派生天然自愈）

### 三条行为纪律

| 情况 | 行为 |
|---|---|
| 旧条目**没标** caliber | **不判失效** —— 可证明才判死（与"坏日期不算过期"同一原则） |
| 失效条目**进注入**，但带 `⚠️ 口径提示: 口径已变（v0/value → v1/value），历史收益不可直接对比` | 它仍是当时那套口径下的结论，有价值但不可比 |
| 失效条目**不进统计** | 准确率回答的是"**现在这一版**判断可不可信"，混进旧口径样本等于自欺 |

### 两处实现坑（测试抓到）

1. **`countable()` 判据要统一**：`accuracyStats` 原来只查"过期"，加了口径后必须同时查两样
   —— 又是一处"改一个判据要扫全部消费点"。
2. **注入路径两条都要标注**：`getPastContextForPrompt` 的 exact-key 分支和 cross-style
   fallback 分支是两条独立 return，只改一条会让"同票同风格"的记忆**不带标注**。

### 验证

`MemoryStaleTest` 6 例（指纹含四项且稳定 / 同口径不失效 / **变口径给人读原因** /
**旧条目不判失效** / **失效不进校准但仍进注入并标注** / 过期与失效双双不计数）

真实指纹抽查：
```
旧条目(无 caliber) 失效? ''
改口径后: 口径已变（v0/value → v1/value），历史收益不可直接对比
```

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 266 / quant 166 / script 18 / analyst 112 / abilities 136 / harness 66 /
app 45 / cli 8 = 859 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做

- **`SETTLEMENT_VERSION` 靠人维护**：机器看不出"我们换了基准指数"。
  纪律：改收益/超额语义时 +1 并写进 CHANGELOG
- **复权因子重建不触发失效**：那会让价格锚变，但当前没有可读的重建代数；
  要做需要 `AdjFactorStore` 暴露一个 epoch
- `consolidate` / 相关性注入仍未做（等样本与分段数据）

---

## 记忆分级与过期：importance + TTL（2026-11-06）

吸收 solon-ai `MemoryTalent` 的 importance→TTL 分级，但**定级依据换掉了**：
它让模型写入时自评，jujin 用**回填的真实结果**定级 —— 因为这里的记忆正是
"要被检验的判断"，让模型给自己打分没有说服力。

### 改动前的问题

`PastEntry` 只有 `date`，`rotate()` 只按年龄砍最老的已结算条目。后果：
**一句未验证的猜测（刚写入）会挤掉一条验证过的高置信经验（只因为它更新）**；
而"错的猜测"与"用户确认的定论"同权、同寿命。

### 分级表

| importance | 语义 | TTL | jujin 的定级依据 |
|---|---|---|---|
| 1–2 | 明显跑输 / 方向错 | 7 天 | `alpha <= -5%` → 1；其余错 → 2 |
| 3–4 | 待验证（pending） | 7 天 | 刚写入，还没有结果 |
| 5 | 方向对但没超额 | 30 天 | "看对了但没能力"，最常见的一档 |
| 6–9 | 有超额（0.5% / 2% / 5% 三档） | 30 天 | 封顶 9 —— **10 只留给用户确认** |
| 10 | 用户确认的定论 | **永久** | 目前无入口，留给后续"用户认可这个判断"的动作 |

### 三处判据上的真实修正（都被测试抓到）

| # | 我第一版写的 | 为什么错 |
|---|---|---|
| 1 | `directionOk = rawReturn * alphaReturn > 0` | **两者同为负时乘积为正** → "跌了且跑输"被判成方向对。改成按决策语义判（BUY 期望涨 / SELL 期望跌 / HOLD ±3% 内） |
| 2 | `rotate()` 只清一次过期就够 | 只加了 exact-key 判断，**fallback 扫描仍会捞到过期条目**并注入。改成统一的 `visible()` 判据，五个注入路径全部套上 |
| 3 | TTL 从判断日起算 | 会把"等待结算的观察期"也算进寿命里。改成**从结算日起算** |

第 2 条尤其值得记：过期清理不是"删一处就好"，**注入路径有五条**
（`getPastContextForPrompt` + fallback / `getPastContextFull` / `getAnalystContextForPrompt` /
`accuracyStats`），漏一条就等于 TTL 没生效。

### 过期 = 不注入、不进校准，但**不删数据**

`decision_ledger` 保留全部决策与结果，这里删的只是"进 prompt 的记忆" —— 统计口径不受影响。
这条边界写进了 `rotate()` 的注释：**过期清理是安全的，因为它删的是上下文，不是证据。**

### 旧数据兼容

现有记忆文件没有这两列 → 读时按 `DEFAULT_IMPORTANCE=3` + `日期 + 7天` 推算过期日，
**不会永久占用，也不会因缺字段被当成永久**。真实文件验证：

```
000001_value.json (旧)  →  importance=3  expiresAt=2026-11-12
```

### 验证

`MemoryImportanceTest` 9 例（超额三档 + 封顶 9 / **显著跑输 1–2 但 7 天不立刻删** /
方向对无超额 = 5 / TTL 四档 / **过期边界** / 坏日期不当过期 /
**TTL 从结算日算** / **旧文件默认值** / **过期不进 prompt**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 266 / quant 166 / script 18 / analyst 106 / abilities 136 / harness 66 /
app 45 / cli 8 = 853 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做

- **importance=10 没有入口**：需要"用户认可这条判断"的动作（工具或 UI），先留空
- **`consolidate`（碎片→洞察）未做**：要等 ≥50 条回填样本才有力，与失效条件分布同一个等待条件
- **相关性注入未做**：`PM input sections:` 日志已就位但还没跑出分段数据，先不动

---

## 失效条件种类分布：只建机制，不建消费方（2026-11-06）

YG 的判断：**指标不多余，但先建机制、用真实使用攒样本，再决策具体怎么走**。
按这个做。

### 它回答的唯一问题

PM 给的失效条件里，有多少是**机器可自动判定**的？

| kind | 可自动 | 判据 |
|---|---|---|
| `price_below` / `price_above` | ✅ | 带数值阈值，直接比价 |
| `metric` | ✅ | 带数值指标，直接比数 |
| `event` | ❌ | 要读新闻/财报才判得出（语义） |

**这个比例决定后续走哪条路**：高 → 建静态预警（`AlertsAbility` 一条阈值规则）；
低 → 让 agent 定期复查（`web_search` 读批价/公告）。在只有个位数样本时先建三条自动化路径，
等于为未知比例下注。

### 实施

| 项 | 内容 |
|---|---|
| `invalidation_kinds(account_id, kind, n)` | 账户库里一张**只记种类与次数**的表 —— **不存条件内容** |
| 计数点 | `DiagnosisStoreV2.save` 里、**幂等闸之后**（同一份结果不重复计） |
| `GET /api/metrics/invalidation` | `byKind`（含每条 `automatable`）+ `automatableRatio` + `sampleSufficient`(<50) |
| 历史持久化 | `invalidation` / `degraded` 已落诊断历史 —— 否则条件文本出了这次请求就没了 |
| 跨账户口径 | **只合计种类与次数**，不含内容 |

### 一个实现坑

计数不能用 `db.dialect().upsertClause(...)` —— 它生成 `n = EXCLUDED.n`（覆盖成 1），
计数器需要的是 `n = n + 1`。改成读改写（账户库单账户单写，冲突面极小）。
**测试直接抓到了**：`expected 4 but was 2`。

### 真实样本（000002，SELL）

```json
[{"kind":"event","value":"深铁借款转增资或地方国资注入资产","window":"1q",
  "why":"修复资产负债表，安全边际与估值锚需重估，空仓理由失效"},
 {"kind":"metric","value":"连续两季销售降幅收窄且经营现金流转正","window":"2q",
  "why":"价值陷阱判断被证伪，基本面企稳可重新评估买入"},
 {"kind":"price_below", ...}]
```

```
conditions: 3 | automatable: 2 | automatableRatio: 0.67
  event       1  automatable=false
  metric      1  automatable=true
  price_below 1  automatable=true
```

**语义也对**：SELL 的失效条件正是"什么情况下该翻多"—— 判断被推翻的方向一致。

### 一个必须记下的行为特征

同一只票同一天重跑**不会**累加计数（在幂等闸之后）。
这是对的（统计的是"不同的判断"，不是"跑了几次"），但也意味着
**样本增长只能靠真实使用** —— 这正是 YG 说的"用起来才有价值"。

### 验证

`InvalidationKindsTest` 3 例（去重 + 大小写归一 / **坏 JSON 返回空而非猜默认值** /
两次诊断累加到 4）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 266 / quant 166 / script 18 / analyst 97 / abilities 136 / harness 66 /
app 45 / cli 8 = 844 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 明确不做（等数据说话）

- **不建静态预警**：等 `automatableRatio` 有 ≥50 条样本
- **不建"agent 定期复查失效条件"**：同上
- **失效条件不进账本**：账本现在只有决策+结果，没有"当时的前提"。
  要不要把 `invalidation` 也写进 `decision_ledger`，等看清它会怎么被用时再说 ——
  现在写进去只会让表变宽而没人读

---

## 结论结构化落地：失效条件 + 降级标记（2026-11-06）

来自"诊股 agent 化"评估的阶段 3。**但它的前提不成立** ——
评估说"PM 契约里已经有 invalidation 字段，现在它只是文本"，
实测 PM 只输出 `decision/confidence/reasoning/position/risk/exit_plan/stockholders_plan`，
**没有失效条件字段**。所以第一步不是"接上"，是**先造字段**。

### 做了什么

| 项 | 内容 |
|---|---|
| **PM 输出** | 新增 `llm_pm_invalidation`：`[{kind, value, window, why}]`，种类 `price_below`/`price_above`/`event`/`metric`，1–3 条 |
| **四条写入路径** | 正常/降级/异常/null **全部**写 `KEY.PM_INVALIDATION`；没给写 `[]` 而不是 null —— 下游要能区分"给了空的"与"这版没字段" |
| **`DiagnosisResult`** | 加 `invalidation`（JSON 文本）+ `degraded` + `degradedReason`；空值归一成 `[]`；新增 `hasInvalidation()` |
| **`DEGRADED` 升结果** | 早停的降级标记原来只活在 `FlowContext`，出了这次运行就没了 |

### 为什么这两样都必须结构化

- **失效条件**：`exit_plan`/`risk` 是给人读的文本，**机器用它做不了事**。
  只有 `{kind, value, window, why}` 才能自动建预警、跑对照回测、写进账本记下
  "当时说什么条件下我会认错"。
- **降级标记**：`HOLD` 是"看过之后判断该持有"，`degraded` 是"**没资格判断**"。
  混为一个是账本污染源 —— 会把"没结论"记成"看空但没跌"。

### 真实输出（600519 light 实测）

```json
[{"kind":"event","value":"Q4净利再度转负","window":"1q","why":"增长停滞被证伪，估值锚下修，方向转空"},
 {"kind":"event","value":"飞天批价跌破1500","window":"30d","why":"核心信心变量证伪，安全边际区间失效"},
 {"kind":"price_above","value":"1580","window":"30d","why":"达到内在价值上沿，安全边际消失，触发止盈评估"}]
```

`decision: HOLD`｜`degraded: false`

**三条里两条带数值阈值 → 可直接自动建预警**；一条是事件型（需语义监控）。

### 验证

`StructuredOutcomeTest` 7 例（正常路径原样透传 / 缺字段写 `[]` /
**降级路径带标记 + 置信度 0 + 空失效条件** / 异常与 null 路径同样写 `[]` /
`hasInvalidation` 判据 / **降级与普通 HOLD 可区分** / null 归一）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 263 / quant 166 / script 18 / analyst 97 / abilities 136 / harness 66 /
app 45 / cli 8 = 841 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做（诚实记录）

**失效条件目前没有消费方** —— 字段落地了，但"自动建 alert / 提交对照回测 /
写进账本"这三条还没接。评估把这步估 2 天，我认为该先看清楚**它的价值是否成立**：
只有 `price_*` 类型能自动化成预警，`event` 类型仍要人/模型判断。
所以下一步更该做的是**统计失效条件的类型分布**（跑一段时间后看有多少条可执行），
而不是先把三条消费路径都建起来。

---

## `ask_analyst`：manager 可以定向追问分析师（2026-11-06）

来自对"诊股 agent 化"评估的吸收 —— 那是固定 DAG **结构上做不到**的事：
分析师只在 `fork` 阶段跑一次，manager 拿到成品摘要，**发现矛盾时无法回问**。

### 方案：追问结果**不进 ctx**

| 方案 | 判定 |
|---|---|
| 写回 `KEY.summary(role)` | ❌ 原始快照被改写 → 历史/缓存指纹/回放全失真 |
| 另开 `KEY.followup(role,n)` | ❌ n 不可穷举 → `PipelineContract` 的启动校验失效 |
| 汇总到 manager 一个键 | ⚠️ 会进 PM 输入与历史快照（污染） |
| **只回给模型的工具返回值** | ✅ **选它**：契约零改动、快照不变、回放不受影响 |

`PipelineContract.produced()` **一行未改**（`validateNode` 只校验声明过的键，
额外键不影响 —— 这条先验证过才敢用）。

### 实施

- `Analyst.ask(ctx, question)` —— 只读入口，复用 `buildContext`，**绝不调 `NodeOutput.put`/`ctx.put`**
- `ResearchManager`：注入 `List<Analyst>`，注册 `ask_analyst(role, question)`
- **预算闸**：单诊断 ≤3 次、同一分析师 ≤1 次、超预算**不调 LLM** 只回一句话让模型收敛
- **token 归属**：`LlmUsageTracker.enterRole("ask:"+role)` → `/api/metrics/llm` 能单独看到追问开销
- **SSE**：不发事件（避免破坏前端节点进度语义），用日志 + token 记账留痕

### 三个实测发现（都不是"照方案做"能得到的）

**① 能力注册了但模型不用 —— 引导没跟上（第四次同类）**

第一次 full 跑：`ask_analyst` 零调用。manager 的 prompt 只写了"识别矛盾"，
没写"矛盾可以用追问解决"。补上 `STEP 3` 的用法与正反例后才触发：
> Good: "产线投产会改变 Q3 折旧假设吗？" Bad: "请详细说明你的分析"

**② 上下文复用省的不是 token，是让前缀 100% 命中**

我原以为复用已构建的上下文能省 18k token/次 —— **错**：上下文就是 prompt，不可能变少。
真正的收益是**前缀完全一致 → 缓存命中**：实测 `ask:role_hot_money` hit=**100%**、
`ask:role_fundamentals` hit=**96%**。命中价约为未命中的 1/10，这才是省钱的地方。

**③ 抓到两个漏预算的分析师（一个是我上一轮自己漏的）**

`AnalystHotMoney` 的第三段（NEWS+SIGNALS）与 `CatalystHunter` 的财报段
仍在用 `item.content()` **原样拼接**，既无条数也无长度预算 →
600519 的 `role_hot_money` 单节点 **130k tokens**（同票其他分析师 4k）。
修掉后同一次 full 的总 prompt 从 **324,864 → 62,391（-81%）**。

> **上一轮的"预算测试"抓不到它**：那个测试只验证了 `budget()`/`formatItem()` 本身正确，
> 没验证**每个分析师是否都用了它们**。函数级测试 ≠ 调用点契约测试。

### 成本实测（full，600519）

```
总 prompt 62,391 · 15 次请求
追问 2 次（role_fundamentals / role_market）合计 5,050 tok = **8.1%**
manager 12,146 tok（含工具回合）
```

在评估定的 **≤15%** 验收线内。

### 验证

`AskAnalystBudgetTest` 6 例（每人 1 次 · 总预算 3 次 · 未知 role 给名单 ·
空问题拒绝 · **快照逐字节不变** · 追问不重入 `analyze`）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 263 / quant 166 / script 18 / analyst 90 / abilities 136 / harness 66 /
app 45 / cli 8 = 834 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做

- **追问不留结构化痕迹**（只有日志 + token）：要审计"问了什么、答了什么"需要新表
  （`diagnosis_followups`），留到需要时再做
- **SSE 可见性**：等 Web UI 重做时一起做
- 评估里的阶段 3（PM 失效条件 → 自动 alert/回测）**前提不存在** ——
  PM 契约里根本没有 `invalidation` 字段，得先造字段

---

## 公开库幂等契约测试（2026-11-06）

### 先说清"只读"这个词错在哪

上一轮我写"公开库只读"，**是错的**：行情数据每天都要补 ——
`ScheduledTasks.collect` 七步（index / K-line / drifted recollect / sector / margin /
valuation / precompute sync）全在写它。

正确的性质是三条：**① 写者白名单**（采集+预计算可写，账户链路只读）·
**② 公开表禁含 `account_id`** · **③ 写入必须幂等/可重采**。

### 为什么放弃"写者白名单"断言

初稿想用 `check-retired.sh` 式断言守第 ① 条。**评估后决定不加**：

- `check-retired.sh` 的价值来自**违规历史**（`LlmGate` 双清单 / 旧 CLI 文案 / 能力池漏
  `contribute` / 画像状态机 —— 同类坑踩过四次）。本规则**零次发生**。
- 触发方式是在 `@Inject Database` 上主动选错，**在 diff 里一眼可见**。
- 断言防的是"看不见的残留"，不是"看得见的误用"。

**改主意（trigger）**：出现账户级行情覆盖需求，或第二个模块开始写公开库。

### 于是真正做了第 ③ 条：幂等契约测试

`PublicStoreIdempotencyTest`（4 例，真实 SQLite）：

| store | 键 | 断言 |
|---|---|---|
| `FinDataStore` | code + report_date | 写两次行数不变 + **覆盖后值生效** |
| `PrecomputedFactorStore` | code + as_of | 因子/技术指标写两次行数不变 |
| `MarketDailyStore` | as_of + code | 同日快照重写不翻倍 |

**为什么这条值得做**：任何 bean 一个 `@Inject Database` 就能写公开库，
"只有采集链路写"不是设计保证的；而**无键追加会让重采堆重复行、且不报错**。

### 探针抓出测试本身的弱点（关键）

第一版只断"行数不变"。探针（把 `FinDataStore` 的 upsert 子句去掉，变成无键 INSERT）**测试照样绿** ——
因为主键冲突抛异常后**被 try/catch 吞掉**了，行数自然不变。

补上**覆盖语义断言**（写 revenue=999 后读回必须是 999）再探针：

```
❌ expected: <999.0> but was: <100.0>
   同键重写必须覆盖（新值生效）—— 只断行数会漏掉「第二次写被静默吞掉」这种退化
```

**这是本轮最有价值的一条**：断言"没变多"和断言"真的写进去了"是两件事，
前者会被"写失败但被吞"骗过。

### 另外

三个公开 store 的类 javadoc 补了所有权说明（写者白名单 / 禁含 account_id / 必须幂等）
—— 放在下一个人一定读到的地方，而不是 CI 门禁。

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 263 / quant 166 / script 18 / analyst 84 / abilities 136 / harness 66 /
app 45 / cli 8 = 828 passed`，0 failure，skip 2。`check-retired.sh` ✅

---

## 存储分层：公开库 / 账户私有库（2026-11-06）

YG 提出"按账号分库、行情数据作为公开 RAG 数据单独一个库"，参考 cindy。
落地后的规划见 **`jujin-agent-storage-layering.md`**。

### 先说清 cindy 的启发是什么

cindy **没有本地持久层**（`packages/` 下无 sqlite/db 包），所以能迁移的是**两条原则**、
不是文件布局：

1. **accountId 是贯穿每层的一等维度**（`auth-client.selectAccount(loginTicket, accountId)`）
2. **共享资产与账号数据分离，跨边界剥身份**（`providerShareCatalog.ts` 逐跳去掉账号身份）

### 现状审计（改动前）

| 归属 | 位置 | 状态 |
|---|---|---|
| 公开 | `market.db`（`daily_chunk`/`market_context`） | ✅ 已独立 |
| 公开 | `fundamentals.db` 的 `fin_data`/`precomputed_factors`/`tech_indicators` | ✅ 已独立 |
| **私有** | `decision_ledger`/`node_attribution` **在 `fundamentals.db` 里** | ❌ **混装，且无 `account_id` 列** |
| 私有 | `accounts/<id>/{sessions,watchlist,inbox}` | ✅ 已分区 |
| 私有 | `portfolio.json`/`alerts.json`/`profiles/`/报告/文档索引 | ❌ 不在 `accounts/<id>/` 下 |

**真问题不是"没分库"，是 account 没成为一等维度** —— 没有 `account_id` 的分库，
只是把同一批无名数据切成多个文件。

### 实施

| 项 | 内容 |
|---|---|
| `AccountDatabases` | 每账户惰性打开 `store/accounts/<id>/account.db`；**建目录**（sqlite pool 不建父目录，报错是"Failed to warm up connection pool"，看不出是缺目录） |
| `AttributionStore` 账户化 | 两表加 `account_id` + 复合主键；每方法首参 `accountId`；**每账户首次访问才建表** |
| 身份贯穿 | `KEY.ACCOUNT_ID` 在 `AnalyseGraph` 入口写一次 → 拦截器/账本直接读（与 cindy 同思路） |
| `DiagnosisPort`/`DiagnosisEngine` | 加 `accountId` 首参；无账户旧签名保留给**回测/重放**，显式落 `_replay`（与真实账户永不相交） |
| `LegacyAccountMigration` | 旧库两张表搬到账户库并 stamp `local`；**带上结果列**；幂等、失败不阻塞启动 |
| 定时任务 / 端点 | 回填**遍历账户各跑各的**；`/api/ledger/stats` 默认当前账户（`?account=` 可指定，**不做跨账户聚合**） |
| 清理 | 删除 3.6GB H2 死文件（`fundamentals.mv.db` 2.9G + `market.mv.db` 500M + 3 trace + 空 `attribution.db`） |

### 测试抓出的四个真 bug（都是"不报错、数据悄悄不对"）

| # | 症状 | 根因 |
|---|---|---|
| 1 | 新账户写入**静默失败** | `ensureTables` 只给 `DEFAULT_ACCOUNT` 建表 → 其他账户拿到**没有表的库**，而"埋点不抛"把错误吞了 |
| 2 | 空 `accountId` **被静默接受** | 校验写在 `try` 内部，被"埋点不抛"吞掉 → 移到 `try` 之前（那是编程错误不是瞬时故障） |
| 3 | 账户库打不开 `Failed to warm up connection pool` | 缺 `store/accounts/<id>/` 目录 |
| 4 | 迁移后历史准确率**凭空消失** | 只搬了"意图"列，漏了 `ret/excess/mae/horizon/backfilled_at` → 已回填变"从未结算"（端到端核对时发现：统计端点读到 0 条） |

### 迁移实测（真实数据）

```
迁移前 fundamentals.db:   decision_ledger 7 行 / node_attribution 105 行
迁移后 accounts/local/account.db: 7 / 105，account_id=local
统计端点: 已回填 1 条 · avgRet 0.0291 / avgExcess -0.1434 / avgMae -0.0898（与迁移前一致）
重启: 迁移 0 行（幂等）
```

### 验证

`AttributionStoreTest` 11 例（+3：**账户隔离**（同名 `diagnosis_id` 两账户各一份）、
**空 accountId 必须报错**、按可信度…（其余为原有））。
`DiagnosisPort` fakes 全部更新到 5 参签名。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 259 / quant 166 / script 18 / analyst 84 / abilities 136 / harness 66 /
app 45 / cli 8 = 824 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做（记录在 storage-layering 文档第五节）

`portfolio.json` / `alerts.json` / `profiles/` / 诊断历史 / 记忆 / 报告 / 文档索引
**仍未账户化**；公开库"只读"目前靠约定（未加结构性断言）；
旧表**有意不 DROP**（删数据不可逆，留给你显式决定）。

---

## 风险辩论装上收敛度测量 + 轮数可见化（2026-11-05）

### 为什么先测量而不是先砍

上一轮我建议"风险辩论 2 轮 → 1 轮"，但当时**只有多空辩论的漂移数据**，
风险辩论（`aggressive/conservative/neutral` × 2 轮）一个数都没有。
按当时的数据去砍，等于用一个我不知道内容的开关换省 3 次调用。

所以这一轮做的是**让决策有数据**，不是替用户拍板。

### 改动

**① 风险辩论接入 `DebateConvergence`**

- 每轮三视角都写完后（`neutral` 是最后一个），记录：
  - **三视角两两相似度的最大值**（`maxPair`）—— 越高越说明"三视角"没区分度，是装饰
  - **与上一轮的漂移**
- `Round` 新增 `kind` 维度（`debate` / `risk`）—— **两类绝不能混着平均**，
  混起来会得出"整体没分歧"的错误结论

**② `/api/metrics/debate` 分开给两组数**

```json
{ "debate": { "sim": …, "drift": … },   // 多空
  "risk":   { "sim": …, "drift": … } }  // 风险三视角
```

**③ 轮数在启动日志可见**

`DIAGNOSIS_DEBATE_ROUNDS` / `DIAGNOSIS_RISK_ROUNDS` 一直是可配置的，但启动时看不到
—— 调参得翻代码。现在启动打印：

```
debate rounds: 3 / risk rounds: 2
```

### 决策判据（下一次真实 full 就会给出）

| 观察 | 结论 |
|---|---|
| `risk.sim` 高（>60%） | 三视角在讲同一件事 → **砍视角**比砍轮次更对 |
| `risk.drift` 高（>50%） | 第 2 轮只是在改写第 1 轮 → **2 轮 → 1 轮** |
| 两者都低 | 风险辩论有信息 → **不动**，和 bull/bear 一样 |

**不需要专门跑 full**：normal 使用中的每一次 full 都会累积这两个数。

### 已知的测量局限（必须说清）

- 相似度是**中文字符二元组 Jaccard**，衡量**措辞重合**，不是语义等价。
  两段用不同说法讲同一件事会被算成"不相似"。
- `maxPair` 取三视角最大值：只要**有一对**雷同就报警 —— 这是刻意的保守取法
  （宁可高估"没区分度"，也不要因为两两平均而掩盖一对重复）。

### 验证

`DebateConvergenceTest` 8 例（+2：**多空与风险分开统计**、**三视角取最大相似度**）。
过程中被自己的测试数据教训了两次：
- 用"多方论据/空方论据"做样本 → 共享"论据"二元组，Jaccard 0.25 ≠ 0（**测试数据的问题，不是代码**）
- 用"激进完全一样的内容/保守完全一样的内容"→ 前缀差异被计入，0.6 ≠ 1.0

两次都改成字面完全相同时才对齐预期 —— **这也说明这个度量对文本差异很敏感，是好事**。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 82 / abilities 136 / harness 66 /
app 45 / cli 8 = 820 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做（明确记录）

- **节点级结果缓存**：设计上可行（`PipelineContract.produced()` 已声明每节点输出集，
  `consumed()` 声明输入集，可做"输入指纹相同则跳过"），但**价值未证**：
  - 同票同日同风格重跑 → 整诊断缓存已覆盖
  - `rerun` 的语义就是"我不信这个结果"，命中缓存反而违背用户意图
  - 跨风格复用分析师产出是最有希望的一条（分析师与风格无关），
    但 `preSearch` 的缓存键含风格 → 收益需实测才能确认
  **结论：先不做**，等有明确的重复计算场景再上。

---

## 诊断管线瘦身：prompt token **113k → 60k（-47%）**（2026-11-05）

基于实测（`/api/metrics/llm` 的 byRole 归属、`node_attribution`、`/api/metrics/debate`），
按"零质量风险"优先做了三项。

### ① 分析师输入预算 —— 真正的杠杆

**先纠正我审计里的一个错误**：我说"搜索结果条数没上限"是**错的** ——
`SearchRouter.search()` 本来就有 top-10 截断（实测新闻分析师只有 2.8k tokens）。

**真正的无界项是 `DataItem`**：每个分析师的 `buildContext` 把 `store.query(...)` 返回的
**全部** item 的 `content` **原样**拼进 prompt，既无条数上限也无单条长度上限。
公告/研报类数据源返回整篇正文 → 单节点 16–28k tokens。

**改动**（`AnalystBase` 新增预算工具）：
- `MAX_ITEMS_PER_ANALYST = 12`，**按可信度降序取前 12**（不是按到达顺序 ——
  否则会砍掉官方公告、留下门户转载）
- `MAX_ITEM_CONTENT_CHARS = 400`（保留开头：数据源的结论通常在开头），截断留 `…`
- 应用到 `News / Sentiment / Policy / Fundamentals / HotMoney / Lockup` 六个节点

**实测（light，同一台机，改前 113,012 → 改后 59,996 tokens）**：

| 节点 | 改前 | 改后 | 变化 |
|---|---|---|---|
| role_lockup | 16,205 → 28,671（中间态） | **1,683** | **-94%** |
| role_news | 14,988 | 2,810 | -81% |
| role_policy | 13,735 | 1,492 | -89% |
| role_sentiment | 14,122 | 2,780 | -80% |
| role_hot_money | 16,043 | 10,194 | -36% |
| role_fundamentals | 4,510 | 3,132 | -31% |

（不同票，非严格 A/B；但量级差异远超票间波动）

### ② 补齐四个节点的输出上限

分析师的 `llm_summary`（≤200 字）、manager（≤600）、辩论（≤600）、风险（≤500）都有上限，
但 **observer / neutral_debate / catalyst / assumptions 完全没有**。

而 **observer 实测 87.2s，是全管线最慢的一步**，产出却只是一段"思考质量评估"。

已补：observer 五个字段各 80–260 字、neutral 六个字段 80–160 字、catalyst 三项、
assumptions 每条 120 字且最多 5 条。

> 速度收益需下一次 full 用 `node_attribution` 复核 —— 按要求不再为验证单独烧 full 跑。

### ③ 辩论历史只带上一轮

`DebateBullBear.java` 原先把**每一轮**的多空原文全塞进输入（每段 ≤600 字），
R3 的输入含 R1+R2 共 ~2,400 字旧文本。

辩论的任务是"**逐点回应对方上一轮**论点" —— 回应只需要上一轮；更早的轮次已被双方
吸收进各自立场。改为只带上一轮。

### 记录：辩论**不砍**

实测多空论据相似度 **17.7%**、轮间漂移 **17.5%**（与"同一方跨轮改写自己"同量级）
→ 双方在讲不同的事，**辩论确实在产出分歧**。所以 bull/bear 3 轮**不动**。
风险辩论（agg/con/neu × 2 轮）是同一批论据换视角再过一遍，建议 2→1 轮，
但**需要 A/B**（判据：PM 决策是否改变），本轮未做。

### 验证

`InputBudgetTest` 5 例（条数上限 / **按可信度优先保留而非到达顺序** / 长文本截断留省略号 /
短文本不动 / 空安全）+ `PromptBudgetTest` 2 例（搜索条数上限生效且明说"本次取前 N 条"）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 82 / abilities 136 / harness 66 /
app 45 / cli 8 = 820 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 审计文档同步修正

`jujin-agent-diagnosis-pipeline-audit.md` 里"条数没上限"那条结论已改正，
并补上实测后的效果列 —— **错误结论留在文档里比没有文档更糟**。

---

## T3 早停：数据不足时不给结论（2026-11-05）

### 先纠正我上一轮说错的一句

我把早停说成"砍延迟"的手段 —— **不对**。正常路径（`failCount ≤ 3`）**一个字节都不会变快**。
它处理的是**异常路径**：7 个分析师里 6 个失败时，别硬凑结论。

### 信号早就在，只是没有消费点

`quality_gate` 会算 `failCount`（0..7）并写进 `KEY.QUALITY_FAILURE_COUNT`。
**此前唯一的消费点**是 `ResearchManager.java:114` —— 只拿它给 manager 加一句"注意降低权重"。

也就是说：**6 个分析师全挂了，照样跑完后面 20+ 次 LLM 调用**，
在残缺输入上产出辩论/计划/交易建议。那不是"更谨慎的判断"，是**幻觉的放大器**。

### 改法：DAG 里加一条 exclusive 短路

```
quality_gate → degraded_gate(exclusive) ─┬─ when quality_failure_count < 6  → manager（原路径）
                                          └─ when quality_failure_count >= 6 → pm（早停）
```

节点数 39 → **40**。门槛 `≥6` 的含义：7 个分析师里 6 个失败，这种诊断本来就不该给建议。

### 关键的三个决定

| 决定 | 为什么 |
|---|---|
| **`pm` 短路时零 LLM 调用** | 否则"早停"只是"少跑几个后续节点"，仍花一次贵模型把残缺输入炼成编出来的结论 |
| **写 `KEY.DEGRADED` 标记** | 降级时决策必然是 HOLD，但"真结论是 HOLD"和"数据不足所以没结论"对用户意义完全不同；**混成一个值会让复盘统计把「没结论」记成「看空但没跌」** |
| **置信度写 0、仓位写 0** | 没有判断就没有置信度。写 50 会被读成"有判断但不确定" |

`PmOutput.commitDegraded()` 输出：`【数据不足，不构成决策建议】7 位分析师中 6 位失败…`

### 验证（6 例，含两条探针）

| 测试 | 证明什么 |
|---|---|
| 阈值边界 5/6 | 恰好卡在 6 生效 |
| 缺 key 按 0 | 老图/单测不会莫名早停 |
| **Java 常量 == DAG 表达式** | 改一处忘另一处会让两条路走出不同结果 |
| **拓扑断言（真读 JSON）** | 表达式对了但没接进图 = 没做。并断言 `quality_gate` **不得**直连 `manager` |
| **XOR 互补** | 两条 `when` 必须恰好命中一条；否则重复执行或死路（引擎会抛 dead end） |
| **零 LLM** | 用计数桩：降级路径 `calls == 0` |

探针验证过断言会红：把 `quality_gate → manager` 加回去 →
`❌ quality_gate 仍直连 manager —— 早停会被绕过`。

### 真跑：正常路径未受影响

`600519` light 诊断走完 **40** 节点，`decision=HOLD confidence=70`（真实 PM 决策，未降级），
日志无 `数据不足降级`。耗时 331s —— 与改动前的 241s 差异属波动，不是回归。

### 验证汇总

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 68 / abilities 136 / harness 66 /
app 45 / cli 8 = 806 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 未做（记录）

- **降级未进诊断结果/报告层**：`DEGRADED` 标记写在 `FlowContext`，但 `DiagnosisResult`
  与报告模板还没暴露它。要看"这次是不是降级"，目前只能看 `REASONING` 文案。
  下一步应把它变成 `DiagnosisResult` 的结构化字段。
- **`failCount` 只统计"分析师失败"**：其他节点（辩论/计划）失败不计入早停判断

---

## 归因数据消费方：`get_diagnosis_timing`（2026-11-05）

### 之前的问题

`node_attribution` 一直在写（`NodeAttributionInterceptor`），但 `slowestNodes()` **零调用方**
—— 纯死数据。它是"我为什么慢"的唯一凭据，却没人读。

这是清单里最后一块"只写不读"。到这一步，两张账本都通了：

| 表 | 回答 | 消费方 |
|---|---|---|
| `node_attribution` | 哪一步慢 / 哪一步失败 | **`get_diagnosis_timing`**（本次） |
| `decision_ledger` | 当时的判断后来对不对 | `get_track_record`（上一轮） |

**工程维度 + 决策维度**，合起来才叫"我能解释自己"。

### 一个工具回答两个不同问题

| 段 | 回答 | 为什么不能合并 |
|---|---|---|
| **最近一次**的 Top N 节点 | "这次为什么慢" | 单次异常 → 看环境/数据 |
| **跨诊断**平均耗时排行 | "一直慢在哪" | 系统性瓶颈 → 要改架构 |

处置完全不同，所以两段都给。**只有 1 次记录时不给平均榜** —— 单次数字是环境波动，
当架构结论会误导（输出里明说"只有 1 次诊断记录，还算不出平均榜"）。

失败节点单独标出：耗时归因不只看慢，也看错。

### 真实问答实测

> 用户："上次诊断为什么那么慢？卡在哪一步"

agent 的回答：

> 最近一次诊断是 **600519（value，2026-11-05）**，8 个计时节点合计 **260.1s**。
>
> | 节点 | 耗时 | 占比 |
> |---|---|---|
> | 投资计划 | 86.7s | 33% |
> | 研报综合 | 63.1s | 24% |
> | 最终决策 | 52.3s | 20% |
> | 关键假设评估 | 19.4s | 7% |
>
> **关键瓶颈在"投资计划"：单步 86.7s，比后面所有分析节点加起来还慢。**
>
> 两个必须说清的限制：
> 1. **只有 1 条诊断记录**，算不出跨诊断平均耗时排行 —— 这一次可能只是环境波动，不能当架构结论
> 2. **这是工程耗时，不是判断质量** —— 判断好坏要看 `get_track_record`

数据、占比、限制条件都对，还主动指出了"工程 vs 判断"两个维度的区别。

### 新增的数据面

`AttributionStore`：
- `latestRun(ticker)` → `RunKey(asOf, market, ticker, style)`
  —— 把"上次"翻译成 `slowestNodes()` 需要的四个精确键
- `avgNodeCost(limit)` → `NodeCost(node, label, avgMs, runs, failures)`
  —— 跨诊断聚合（单条 SQL 的 `AVG` + `SUM(CASE WHEN ok=0)`）
- `runCount()`

### 黄金清单再次显式更新

`diagnosis` 能力从 1 工具变 2 工具，顺序变为
`deep_diagnosis, get_diagnosis_timing` —— 黄金清单同步更新（同上一次：顺序变化必须是显式决定）。

### 验证

`DiagnosisTimingTest` 8 例（READ / **没记录就明说** / 未装配说部署问题 /
按耗时降序 + 占比 / **失败节点标出** / **1 次不给平均榜** / 多次给平均榜且解释意义 /
**指定 code 无记录时不回落到全局**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 63 / abilities 136 / harness 66 /
app 45 / cli 8 = 801 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 能力池现状

**9 能力 / 24 工具**（diagnosis 变为 2 工具）。

---

## 画像多轮引导状态机退场（2026-11-05）

### 为什么删

`ProfileGuidanceAgent`（390 行）+ `ConversationSession`（125 行）是**固定问卷脚本**：
问风险 → 问期限 → 问资金 → 5 步走完，进度按 userId 存在服务端，
模型只负责把用户原话转发进去。

**这等于把模型退化成转发器**。而 agent 化应该反过来：用户怎么聊都行，
模型从对话里提取字段、一次写入。

和之前删 `ChatAgent`(446) + `IntentClassifier` 是同一类清理 —— 那也是一套 if-else 假装是 agent。

### 改了什么

| 项 | 之前 | 现在 |
|---|---|---|
| `setup_profile` | `action=start\|answer` 步进 | **直接给字段**，支持**部分更新** |
| 进度状态 | 服务端 `ConversationSession` 存"第几步" | **无状态**（步进/追问交给模型） |
| HTTP 入口 | `/api/profile/guidance/{start,answer,confirm}` | **删除**（实测 404） |
| 枚举解析 | 只认 `BALANCED` | **中文标签也认**（"稳健型"→BALANCED），解析失败明确报错 |

保留 `GET/PUT /api/profile` 作为低层整条读写接口。

### 删的过程中暴露出三处"问卷时代假设"

这是本次最有价值的部分 —— 三处都不报错，只是**让部分更新静默失效**：

| # | 位置 | 症状 |
|---|---|---|
| 1 | `InvestorProfile.isValid()` | 要求五类字段**全部非空** → 只改风险时校验失败 |
| 2 | `UserProfileStore.save()` | 校验不过就 `warn` 后 **return**（静默丢弃） |
| 3 | `parseProfile()` | 缺任一字段就 NPE → 走"文件损坏"分支 → **存得进去、读不回来** |

三处合起来的效果是：**"我说了改了，但没生效，而且没有任何错误"**。
已改为：`isValid()` 只校验给出的字段（并新增 `isComplete()` 区分"完整画像"）；
`parseProfile` 全字段可缺。

### 真实数据验证

**一句话答三项**（问卷脚本接不住的那种输入）：

> 用户："我比较保守，打算投三年，总共二十万，单笔最多五万"

```json
{ "riskTolerance": "CONSERVATIVE", "horizon": "LONG_TERM",
  "style": null, "totalCapital": 20.0, "maxSinglePosition": 5.0 }
```

agent 还正确指出"三年按 ≥3 年归入长期"、"风格还空着，但它决定选票偏好"。

**部分更新**（只说两项）：

> 用户："风格改成价值投资吧，风险也调成稳健"

```json
{ "riskTolerance": "BALANCED", "horizon": "LONG_TERM",   ← 保留
  "style": "VALUE", "totalCapital": 20.0,                 ← 保留
  "maxSinglePosition": 5.0,                               ← 保留
  "createdAt": "…17:55:01", "updatedAt": "…17:55:13" }    ← 创建时间未动
```

### 退场断言（`check-retired.sh` 新增 5 条）

`ProfileGuidanceAgent` / `ConversationSession` / `StartGuidance` / `AnswerGuidance` / `ConfirmProfile`
—— 探针验证过能拦住（插一行 `new ConversationSession()` → ❌ 退出码 1）。

### 验证

旧路由实测 **404**；能力池仍 **9 能力 / 23 工具**；
`ProfileAbilityTest` 9 例（一次写多字段 / **部分更新保留其他字段** / **中文标签** /
未知值明确报错不静默回落 / 空调用拒绝 / 资金非正拒绝 / 未设置要指路 / 回显）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 63 / abilities 128 / harness 66 /
app 45 / cli 8 = 793 passed`，0 failure，skip 2。`check-retired.sh` ✅

### 记录

- `jujin-agent-multiuser-downsink.md` 里仍提到 `ProfileGuidanceAgent`（历史设计文档，
  描述的是当时形态；按"以实际代码为准"不改历史文档，但新文档不应再引用它）

---

## 决策复盘能力：`get_track_record`（第 9 个能力）(2026-11-05)

让 agent 能回答**"我准不准"** —— 之前它只能答"我用了 7 位分析师 + 辩论"，
那是**论证过程**，不是**历史表现**。

### 为什么独立成能力（而不是塞进 profile）

投资画像回答"**你是谁**"（用户的事实），复盘回答"**我判断得准不准**"（agent 自己的事实）。
主体不同，混在一起概念就糊了。

能力池：**9 能力 / 23 工具**
```
backtest 4 · market 6 · web 3 · document 2 · report 2 · portfolio 2 · profile 2
diagnosis 1 · trackrecord 1
```

### 输出纪律（比数字更重要，7 个测试钉住）

| 纪律 | 为什么 |
|---|---|
| **没数据 → "还没有结算"，不给 0%** | 0% 会被读成"一次都没对"；实际是"还没到期" |
| **样本不足时，冷水在数字前面** | 先给数就会被当结论 —— 1 条样本也能算出 100% 胜率 |
| **方向命中与超额命中分开报** | 牛市里看多几乎必对，那不是能力 |
| **HOLD 不计入方向统计**（并在输出里说明） | HOLD 没有方向预期 |
| **校准给出"该怎么用"** | 不只报"宣称 85% → 实际 0%"，还要说"应下调该权重" |

### 真实问答实测（这是最有价值的一段）

问："你之前的判断准不准？拿数据说话"

agent 的回答（摘要）：

> **现有数据不能支持「准」或「不准」，因为样本只有 1 条**
>
> | 指标 | 数值 | 怎么读 |
> |---|---|---|
> | 方向命中 | 100%（1/1） | 方向看对了，这次涨了 |
> | **超额命中** | **0.0%** | 但跑输基准 |
> | 平均超额 | −14.3% | 同期基准涨约 17%，错过一大截 |
>
> **把这两项分开看，是这次最重要的信息**：方向命中 100% 听起来不错，
> 但超额 0%、−14.3%，意味着那次是**上涨行情里的跟随性判断**：
> 股票涨是市场涨，并非我的判断选中了它。
>
> 1/1 和 0/1 之间没有任何可推断性 —— **我不会拿这个说自己准，也不会说不准**。

**它没有拿 1 条样本吹自己**，而且把"两项分开"的用意读出来了。工具的输出纪律达到了目的。

### 它顺便抓出一处过时文案

回答末尾提到："`list_strategies` 返回的提示里写着回测「运行入口尚未开放」" ——
但 `run_backtest` 上一轮就做完了。已改为真实入口（提交-查询两段式），并说明耗时。

> 这是我第三次遇到"能力做完了但引导文案没跟上"。
> **文案不报错，只会把模型引到一条不存在的路上。**

### 黄金清单显式更新

新增能力改变了工具顺序（`report < trackrecord < web`），
`PrefixStabilityTest` 的黄金清单**显式加了 `get_track_record`** ——
这正是设计意图：顺序变化必须是"我知道这会清一次缓存"的决定，而不是悄悄漂移。

### 验证

`TrackRecordAbilityTest` 7 例（READ 工具 / **没数据说未结算不给 0%** /
**样本不足的冷水在数字前** / 方向超额分开 / HOLD 排除并说明 / 校准给出用法 / 按策略过滤）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 63 / abilities 136 / harness 66 /
app 45 / cli 8 = 801 passed`，0 failure，skip 2。`check-retired.sh` ✅

---

## 账本结论视图 `GET /api/ledger/stats`（2026-11-05）

回填只让数据**可用**，这一步才让数据**可用** —— 用户要的是"这个策略准不准"
"置信度 80 是不是真的 80%"，不是一行行 ret/excess。

### 三个口径（每个都对应一种"会给错结论"的实现方式）

| 口径 | 本实现 | 如果搞错会怎样 |
|---|---|---|
| **方向正确** | BUY/OVERWEIGHT 期望 `ret>0`；SELL/UNDERWEIGHT 期望 `ret<0`；**HOLD 不计入** | 一律"涨=对" → SELL 判对了会被记成错；HOLD 计入 → 稀释胜率并被读成"看对了" |
| **超额正确** | `excess > 0`，与方向**分开统计** | 混成一个数 → 牛市里看多几乎必对，被当成能力 |
| **样本充分性** | < 10 条标 `sufficient: false` + notes 提示 | 1 条也能算出"100% 胜率"，单独展示就是误导 |

**置信度校准**按 8 档分桶（<50/50-60/…/90+），对比"宣称置信度"与"实际方向正确率"。
这是账本的最终目的：若 80+ 桶实际只有 55%，说明**置信度这个数在骗人**，
比任何 prompt 调整都重要。

### 实施中被抓到的两个真 bug

**① `horizon` 用 `TreeMap<String>` 会排成 `h120 < h40`**（字典序）——
展示时"40 天"排在"120 天"后面像乱了。改为按数值分组。

**② `confidence` 单位在真实库里两种并存**：`70.0`（诊断写入）与 `0.82`（早期手工/脚本）。
不归一会把 `0.85` 分进 "<50" 桶、算出"宣称置信度 0.85%"——**而且不会报错**。
已加 `normalizeConfidence`（≤1 视为分数×100）+ 单测钉住"两种单位落同一桶"，
并把这个口径写进 `PendingDecision` 的 javadoc（规范 = **0–100**）。

> 这两个都是"看起来正常、数字是错的"，正是统计类代码最难发现的一类问题。

### 真实数据实测

```
GET /api/ledger/stats   （账本里 1 条已回填：2024-08-01 BUY / value / 120 天）
  byStrategy[value]:  samples=1  directionHitRate=1.0  excessHitRate=0.0
                      avgRet=+2.91%  avgExcess=-14.34%  avgMae=-8.98%
                      avgConfidence=82.0  sufficient=false
  calibration[80-90]: claimedAvgPercent=82.0  actualHitRate=1.0  sufficient=false
  notes: ["有方向样本仅 1 条（<10），下面的比例只作参考，不足以当结论。",
          "「方向正确」= BUY/OVERWEIGHT 期望涨…「超额正确」= 跑赢基准 —— 两者分开看…"]
```

未回填的那条（2026-11-05，未到期）**不在统计里**（`backfilled_at IS NULL`）。

### 验证

`LedgerStatsTest` 11 例：方向口径按决策区分 · **HOLD 排除在方向统计外** ·
**方向对/超额对分开** · 样本不足标记 + notes · 样本够时不误报 ·
**null 结果跳过而非当 0** · 校准暴露过度自信 · 两种置信度单位同桶 · 分档边界 · 空账本说明 · 按 horizon 分组。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 63 / abilities 129 / harness 66 /
app 45 / cli 8 = 794 passed`，0 failure，skip 2。

### 未做（记录）

- **尚未做成 agent 工具**：现在只有 HTTP 端点。做成工具后用户问"你准不准"
  agent 能直接拿出自己的历史命中率 —— 那才是"能自我复盘"的完整形态。
- 分市场/分风格维度未做（当前按 strategy / horizon 两个维度）

---

## 决策账本回填：让账本回答"我准不准"（2026-11-05）

### 为什么做它

`decision_ledger` 每诊断写一行，但四个结果字段（`horizon_days` / `ret_at_horizon` /
`excess_at_horizon` / `mae`）**全是空的** —— 于是它只是日志，能回答"当时判了什么"，
**回答不了"后来对不对"**。而准确性是金融垂类 agent 唯一真正重要的东西。

而且它是清单里**唯一价值随时间累积**的项：今天不回填，那天就永久缺样本。
它一直在每天写入，只是写进去的东西用不了。

### 四组口径（都必须显式，不能"大致"）

| 口径 | 本实现 | 为什么 |
|---|---|---|
| **到期 horizon** | 策略的 `suggestedDays()`（value 120 / garp 80 / aigu·pullback 60 / momentum 40），未知策略回落 20 | 不同策略持仓周期差 3 倍，用固定值会把短周期策略全算成"未到期" |
| **入场价** | `asOf` **之后**第一个交易日收盘（前复权） | 用 asOf 当天收盘 = "收盘后决策、收盘价成交"，是**前视偏差** |
| **超额** | 个股收益 − 策略基准收益 | 牛市里什么都涨，"绝对收益"分不清能力与运气 |
| **MAE** | 持有期内最低收盘相对入场价的跌幅 | 终点收益不反映"中途要扛多少"，而**扛不住就会提前卖** |

**"数据不足"绝不填 0**：停牌/退市/区间未入库 → 三个结果字段写 `null`。
填 0 会把"不知道"变成"持平"，并**永久污染后续所有统计**（累积型数据，前面错一次后面全错）。

### 三处工程决定

1. **`PendingDecision` 用强类型而非 `Map`** —— 回填是累积数据，字段名写错不报错，
   只会把一批统计悄悄算错，然后就一直是错的。
2. **空数据也写 `backfilled_at`** —— 否则每天重扫同一批"没有数据的"，日志噪声且浪费。
   写 null + 记时间 = "已尝试、确实没有"。
3. **`NaN → null`** —— 基准缺失时超额算不出来，存 `null` 而不是把 `NaN` 写进库。

### 接入与可验证

- 挂在**每日 collect 任务尾部**（在采集/预计算之后，因为它依赖已入库日线）
- 额外给 `POST /api/maintenance/ledger-backfill?today=YYYY-MM-DD` ——
  **把"cron 才能干的事"变成可手动触发、可观察**（定时任务的问题是要等到明天才发现）

### 真实数据验证（真跑，不是断言）

**写入路径**（真实诊断 600519，light，241 秒）：
```
CN:600519:value:2026-11-05  HOLD  conf=70  horizon=NULL  ret=NULL  ← 待回填状态
node_attribution: plan 86.7s / manager 63.1s / pm 52.3s / assumptions 19.4s
```

**回填结果**（造一条 2024-08-01 的 BUY，真实日线计算）：
```
CN:600519:value:2024-08-01  BUY  horizon=120
  ret    =  +2.91%     ← 绝对收益为正
  excess = -14.34%     ← 但跑输基准 14.3 个百分点
  mae    =  -8.98%     ← 中途最多要扛 -9%
```

**这就是账本存在的意义**：绝对收益 +2.91% 看着"没错"，但它**大幅跑输基准** ——
方向对、机会成本错。没有回填，这个判断永远不会被检验。

同时 2026-11-05 那条**保持未回填**（未到期，正确）。

### 验证

`LedgerBackfillTest` 5 例（有数据算出收益/超额/MAE / **未到期一条不动** /
**数据不足写 null 且不留在队列** / 重跑覆盖不堆行 / **未知策略回落默认 horizon 而非跳过**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 63 / abilities 118 / harness 66 /
app 45 / cli 8 = 783 passed`，0 failure，skip 2。

### 未做（记录）

- **回填派生的统计视图未做**：按 strategy/horizon 汇总胜率、超额分布、置信度校准曲线
  —— 数据现在有了，但还没有"读它"的地方（`lossless` 数据 vs 可读结论，是两步）
- **MAE 用收盘而非最低价**：与收益口径一致，但会**低估**真实痛感；若将来要"扛不住"的
  精确度量，应改用 `low()`
- **多 horizon 横切（5/20/60）未做**：当前一条决策只按策略自身周期回填一次

---

## LLM 缓存计量 + 前缀不变性断言（2026-11-05）

按评估结论实施两件：**度量**（现在零可观测）+ **前缀黄金清单**（防边界回落）。
Tianshu 的自适应决策/压缩策略**不搬**（样本量不够、jujin 没有 compaction）。

### 一、`LlmUsageTracker` + `GET /api/metrics/llm`

| 记什么 | 为什么 |
|---|---|
| `promptTokens` / `completionTokens` | 基础量 |
| `cacheHitTokens` / `cacheMissTokens` / `cacheHitRate` | **前缀缓存有没有生效** |
| **`avgFirstTokenMs` / `maxFirstTokenMs`** | **对本地单用户 agent，省时间比省钱重要一个量级** |

**两处刻意的设计**：
- **无数据返回 -1 而非 0** —— `-1` 表示"provider 未上报"，`0` 会被读成"一次都没命中"
- **兼容两种口径**：DeepSeek 的 `prompt_cache_hit_tokens`/`prompt_cache_miss_tokens`
  与 Anthropic 的 `cache_read_input_tokens`；缺字段按**全 miss** 计（宁可低估，不虚报）

流式加了 `stream_options.include_usage` —— 不加这个，上游最后一帧不回 usage，命中率就没数据源。
`LlmStreamParser` 负责把那一帧捞出来。

### 二、前缀黄金清单（`PrefixStabilityTest`）

锚的是 DeepSeek/GLM 那类 **exact-prefix 持久缓存**的前提：
**前缀一个字节变了，整段缓存作废**。而 jujin 每次请求都发 21 个工具定义。

三条断言：
1. **工具顺序钉成黄金清单** —— 顺序变化必须是显式决定（改清单 = 承认"接受一次全量重算"）
2. **同一能力池两次物化逐字节相同**
3. **账户切换不改变前缀**（否则同一用户切账户就掉缓存）

**过程中被自己抓到的两件事**（都说明"以为的契约"不等于"真实契约"）：
- 我最初断言"工具全局按名字排序" —— **错**，实际是"按能力 id 升序分组、组内能力自身顺序"
- 我最初用"两次物化互相比"作为顺序断言 —— **它拦不住**：两者同源，改成反转能力排序后照样通过。
  换成黄金清单后，把 `AbilityCatalog` 排序反转立即红并给出提示
  「工具顺序变了 → LLM 前缀缓存作废」。

### 三、实测数据（真跑，两次对话 / 4 次 LLM 调用）

```
请求数        4
prompt        12,264 tokens（每次平均 3,066）
命中          8,832（每次 2,208）      ← 与"21 个工具定义 ~2,000 tokens"吻合
未命中        3,432（每次 858）
命中率        72.0%
首 token      均值 786ms，最大 884ms
模型          deepseek-v4-flash ×4
```

**这组数验证了评估里的判断**：前缀确实被缓存了，且省下的正是工具定义那部分。
**也说明"命中率"是可以被打破的** —— 现在稳定是"碰巧的"（按 id 排序 + `LinkedHashMap` 保序），
黄金清单就是那道防线。

### 验证

`LlmUsageTrackerTest` 7 例（累计 / **无数据 -1 不是 0** / 非流式不污染首 token 均值 /
DeepSeek 口径 / Anthropic 口径 / 缺字段按全 miss / null usage 仍计次）
+ `PrefixStabilityTest` 4 例（黄金清单 / 重复物化一致 / 逐字节稳定 / 账户切换不变）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 63 / abilities 113 / harness 66 /
app 45 / cli 8 = 778 passed`，0 failure，skip 2。

### 记录：评估文档

完整评估在 `jujin-agent-llm-cache-eval.md`：三层拆分、逐层该搬/不该搬、
以及"将来什么时候该搬自适应决策"的触发条件（多用户或批量诊断）。

---

## `run_backtest` 落地：形态从"同步等待"改成"提交-查询"（2026-11-05）

### 先说结论：我上一轮推荐的形态 B 被实测否掉了

上一轮我判断"同步 + 进度"够用。**实测推翻了这个判断**：

| 实测 | 数字 |
|---|---|
| 64 个交易日（2024-06-03~08-30）单次回测 | **303 秒** |
| 客户端 HTTP 等待上限 | 420 秒（已超时） |
| 线性外推 1 年 | ≈ 20 分钟 |

**症状**：客户端先超时断开，服务端还在跑 —— 用户既拿不到结果，也不知道它在跑。
这正是我自己写的判据"**单次回测 P95 > 3 分钟 → 升到提交-查询形态**"，当场命中。

### 改成形态 C：提交即返回 runId

| 工具 | 行为 |
|---|---|
| `run_backtest` | 参数校验 → **立即返回 runId** → 虚拟线程里跑，逐日推 `backtest_day` 进度 |
| `get_backtest_result(runId)` | 查状态/结果：RUNNING 给百分比，DONE 给指标，FAILED 给原因 |

`BacktestRuns`（内存登记表）持有句柄 —— **不落盘**：runId 是运行句柄不是业务数据，
重启后让用户重跑比"查到三天前的半成品"更清楚。

**实测确认**：提交后 agent 正确回复"已提交，runId=bt-1，约 1%，我不会在这里空转等待"，
并自己补了两条口径提醒（策略级组合回测 ≠ 单票；区间短统计意义有限）。

### Agent 自己抓出一个"数字自相矛盾"，查清是标签误导

它跑完一次空仓回测后指出：收益 0%、基准 −12.45%，但 alpha 报 −2.50%，
"如果真是 0% 收益，超额应当是 +12.45%，不可能是 −2.50% —— 肯定有一处错了"。

**查证结果：公式没错，是我们标签写错。**

`alpha = annReturn − (rf + (benchAnn − rf) × β)`，`rf` 默认 **2.5%**；
0 仓时 β=0 → `alpha = 0 − 2.5% = −2.50%`。这是 **Jensen α**，不是"组合−基准"。

两个数差 17 个百分点，而字段注释写的是"超额收益（CAPM β 调整）"——
**读的人只会看前半句**。所以这是真问题（误导），不是 agent 误判。

### 结果报告的两处防线（都有测试钉住）

| 防线 | 为什么 |
|---|---|
| **0 笔成交顶部告警** | "0 收益 / 0 回撤 / 0 夏普"读起来像"策略很稳"，实际是空仓默认值 |
| **两个口径都印**：简单超额（组合−基准）与 Jensen α（β 调整） | 差十几个百分点，只印一个必然被误读 |

### 顺手清掉 11 处失效的 CLI 提示

错误信息里还在教用户跑旧 CLI 的 `precompute` / `collect` —— **旧 CLI 早已删除**。
已全部改成真实可用的 `POST /api/precompute/factor` / `POST /api/data/collect`。

这类文案不会报错，只会让人按着一条不存在的路走。

### 验证

`RunBacktestTest` 11 例（提交/查询成对存在 / 未知策略给清单 / 日期格式 / 区间倒置 /
区间上限 / 资金非正 / **引擎未就绪说部署问题** / 别名规范化 / 未知 runId /
**0 笔成交顶部告警 + 两个口径都印**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 257 / quant 166 / script 18 / analyst 56 / abilities 113 / harness 62 /
app 45 / cli 8 = 767 passed`，0 failure，skip 2。
`bash scripts/check-retired.sh` → ✅（已挂 `mvn verify`，`inherited=false` 只在根模块跑）

### 端到端实测数据（留档）

```
预计算：727 交易日 / 874,217 因子行（约 8 分钟，progressPct 100）
回测：momentum / 2024-06-03~08-30 / 64 交易日 / 303s / 0 笔成交
事件流：backtest_day 289 帧 → backtest_done
```

---

## 管线跑通：前端最小改动 + 启动期修掉 6 个潜伏 bug（2026-11-05）

YG 指令："先能跑。但要知道 Web UI 我们会**彻底重做**，现在改的目的只是让管线通畅。"

### 前端：只做"能跑"的最小改动（不重写）

`ChatView.vue`（470 行）改动三处：

| 改动 | 说明 |
|---|---|
| 响应处理 | 6 种 `ChatResponse` 分支 → 只留 `data.text`（后端已统一 `TEXT`） |
| 进度通道 | `startDiagnosisProgress(code, streamUrl)` → `startSessionProgress()`，订阅 `GET /api/sessions/main/events?after=N` |
| 死代码 | 删 `formatDiagnosisReport` / `formatDiagnosisReportFromEvent`（已无调用方） |

进度渲染：`diagnosis_node` → 百分比 + 节点名；`turn_state` → 运行中 / 等待答复 / 完成；
`resync` → 带自己的 seq 重连。`vue-tsc` + `vite build` 均通过。

### 启动期连续暴露 6 个潜伏 bug（都在真跑时才现形）

| # | 问题 | 性质 |
|---|---|---|
| 1 | `bin/backend.sh` 的 install 列表没有新模块 | 脚本没跟上模块拆分 |
| 2 | `POST /api/chat/async` 未列入 `LlmGate.LLM_PATHS` | **启动守卫直接拦下** —— 这正是它存在的意义 |
| 3 | `GET /api/sessions` 等被误判为 LLM 路径 | 分类错误：读事件流/读能力目录/发控制信号都不调模型 |
| 4 | `ProfileGuidanceAgent` 被两个模块重复绑定 | `Multiple services match` |
| 5 | `@Inject` 落在 `DocumentAbility` 的 **final 字段**上 | 我早前插字段时错位；容器首次实例化才报 |
| 6 | `ctx.sendJson(200, JsonUtils.stringify(...))` **双重编码** | 响应成了 `"{\"a\":1}"`（字符串套 JSON），前端 `JSON.parse` 后拿到字符串 |

第 3、6 条尤其值得记：前者让"未配 key 时连历史都 503"，后者让**接口看起来正常但数据是错的**。

### 能力池接全：8 个能力 / 20 个工具

之前只 `contribute` 了 `backtest` 与 `profile`，其余 6 个只 `bind` 未 `contribute` ——
类能构造，但**能力池是空的**，于是 agent 手里没有工具（而日志一切正常）。

顺手把 `DiagnosisAbility` / `PortfolioAbility` 的依赖从 `AnalyseGraph`（具体类）改为
`DiagnosisPort`（接口）—— 容器里绑的本来就是 `DiagnosisEngine`，能力层不该认识具体图。

### 端到端实测（真跑，不是断言）

```
GET /api/abilities → 能力 8 | 工具 20
   market 6 · web 3 · document 2 · report 2 · diagnosis 1 · portfolio 2 · backtest 2 · profile 2
   需审批：add_to_watchlist · remove_from_watchlist · save_report · setup_profile · web_fetch · web_search

POST /api/chat {"message":"茅台多少钱"} → 200 + 真实行情表格

会话事件流（这就是"真正的 agent"的证据链）：
 1 turn_state      RUNNING            ← TurnRunner
 2 turn_started                       ← AgentLoop
 3 model_responded toolCalls=1        ← **模型自己决定调工具**
 4 tool_started    get_quote
 5 tool_finished   get_quote ✓ 104ms
 6 turn_started
 7 model_responded toolCalls=0        ← 模型收尾
 8 finished
 9 turn_state      IDLE
10 message         user: 茅台多少钱
11 message         assistant: | 项目 | 数值 | …
```

### 修掉两处"事件流黑盒"

- **`AgentLoop` 的 sink 传了 `null`** → `tool_started`/`tool_finished` 全丢，
  客户端只看得到 `turn_state` 的 RUNNING/IDLE，中间调了什么完全不可见。现已桥接到会话流。
- **异步端点不写历史** → "异步问的话"永远不出现在历史里。已补（与同步一致）。

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 256 / quant 166 / script 18 / analyst 53 / abilities 102 / harness 62 /
app 45 / cli 8 = 752 passed`，0 failure，skip 2。

`bash scripts/check-retired.sh` → ✅

### 记录：Web UI 要彻底重做

现在只是**管线通畅**，不是最终形态。重做时按完整 agent 形态：

- 对话区以**事件流为唯一数据源**（`message` / `tool_started|finished` / `diagnosis_node` / `turn_state`），
  而不是"发请求等响应"
- 工具调用可见、可折叠（`tool_finished` 已带 `elapsedMs`）
- `AWAITING_USER` 要变成真正的交互（审批按钮 → `POST /api/sessions/{id}/approvals`）
- 中断按钮 → `POST /api/sessions/{id}/interrupt`
- 能力清单页直接读 `GET /api/abilities`（8 能力 / 20 工具 / 6 个需审批已由服务端算好）

---

## 停掉兼容性妥协：历史并入事件流，兼容垫片全清（2026-11-05）

YG 指令："这次整体重构过程，不必考虑兼容性和破坏性变更，毕竟我们要让 jujin-agent
成为真正一个真正的 agent。"

按此把这一路攒下的**兼容垫片**全部拆掉，并把上一轮"保留 `ChatMemory`"这个妥协也解决了。

### 一、对话历史并入事件流（这是最关键的一处）

上一轮我保留 `ChatMemory` 的理由是"会话事件流只记事件，不记正文，删了就丢历史"。
**那是把一个设计缺陷当成了约束** —— 正确做法是让事件流也记正文：

```java
rec.message("user", "茅台多少钱");
rec.message("assistant", "1680.50");
```

新增 `message` 事件类型 + `SessionStore.messages(...)`，`SessionRecorder.message(...)`
与 agent 事件**共用同一个 seq 计数器** —— 于是：

> **历史是事件流的投影，不再有第二个真相。**

此前"历史里有、事件流里没有"这种不一致，无从判断是谁的问题；现在不存在。

**已删**：`ChatMemory`（181 行）+ `ChatMessage`（27 行）+ 整个 `chat` 包。

### 二、`GET/DELETE` 会话语义随之修正

| 端点 | 之前 | 现在 |
|---|---|---|
| `GET /api/chat/history` | 从 `ChatMemory` 读 | **从事件流投影**（`message` 事件，最近 100 条） |
| `DELETE /api/chat/session` | 物理删除消息 | **归档**（`visible=false`）—— 事件流是回放与复盘的唯一依据，删了就无法解释"当时为什么这么判断" |

会话 id 规则收进 `data/session/Sessions`（`main()`），不再在调用点拼字符串 ——
它同时出现在文件路径、SSE 路径参数、前端路由、日志里，任何一处拼法不同就是"点进去是另一个会话"。

### 三、拆掉的兼容垫片

| 垫片 | 处理 |
|---|---|
| `ToolSpec(name, description, schema)` 三参构造 | **删**（`whenToUse`/`sensitivity` 必填） |
| `AbilityContext(account, name, market)` 三参构造 | **删**（事件出口必填，`NOOP` 显式传） |
| `DiagnosisPort.light/full` 三参默认实现 | **删** —— listener 改为**必填** |
| `DiagnosisAbility.deepDiagnosis(account, market)` 三参重载 | **删** |
| `AgentTurn.body(account, market, msg)` 三参重载 | **保留**（内部委托，非垫片） |

**`DiagnosisPort` 那条值得单独说**：原来留了"可以传 `null` listener"的签名，
等于给了"忘了传"的机会 —— 而忘了的后果是客户端在几十秒里只能看到"卡住"。
**进度不是锦上添花，所以它不该是可选的。**

### 四、断言扩展并验证

`scripts/check-retired.sh` 增加 `ChatMemory` / `ChatMessage`。
仍按"跳过纯注释行"处理（注释里的历史上下文有价值）。

`bash scripts/check-retired.sh` → `✅ 退场符号与依赖方向均合规`

### 验证

新增 `SessionMessagesTest` 5 例（消息往返有序 / **与 turn/进度共享一条时间线** /
账户隔离 / null 正文变空串而非丢失 / **归档后消息仍在**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 256 / quant 166 / script 18 / analyst 53 / abilities 102 / harness 62 /
app 45 / cli 8 = 752 passed`，0 failure，skip 2。

`jujin-agent-app` 主代码 **6,447 行**（cutover 前约 7,000+）。

### 仍未做的（不是妥协，是下一步）

- **前端未改**：`web/` 仍按旧的 6 种响应类型解析。按本次指令不需要兼容，所以前端要**重写**
  为"订阅会话事件流 + 渲染 Envelope"，而不是打补丁
- **`check-retired.sh` 未挂进 `mvn` 生命周期**

---

## CUTOVER：规则路由整体退场，对话一律走能力池（2026-11-05）

按 `jujin-agent-chatagent-retirement.md` 的清单执行，并把**防复活断言**落成脚本。

### 删掉的东西

| 删除 | 行数 | 理由 |
|---|---|---|
| `ChatAgent` | 446 | 路由层：8 个 `case` 已由能力池工具取代 |
| `IntentClassifier` | —— | 意图识别被"模型选工具"取代 |
| `ChatResponse`（sealed，6 种） | —— | 响应统一为纯文本；`diagnosisStreaming` 随它一起消失 |
| `serializeResponse` + 其分派 | —— | 没有多态响应就不需要序列化分派 |

**`chat` 包从 446+ 行降到 208 行**（只剩 `ChatMemory` 181 + `ChatMessage` 27）。

### 保留的一处，以及为什么

**`ChatMemory` 保留** —— `GetHistory` / `ClearSession` 靠它。原因是一个真实的能力缺口：

> **会话事件流只记事件，不记消息正文。** 删掉 `ChatMemory` 就会失去对话历史
> （`SessionStore` 里有 `turn_started`/`tool_started`/`diagnosis_node`，但没有"用户说了什么、助手答了什么"）。

**这是有意的记录**：`ChatMemory` → `Session` 的合并需要先给 `SessionStore` 加 `message` 事件类型。
没做，是因为它跟"路由退场"是两件事 —— 混在一起做会让这次 cutover 无法单独回滚验证。

### `scripts/check-retired.sh`

断言两类东西，命中即非零退出：

**① 退场符号不得复活**：`routeIntent` · `handleGeneralChat` · `diagnosisStreaming` ·
`ChatAgent` · `IntentClassifier` · `ChatResponse` · `ShadowRunner` · `shadow_turn`

**② 依赖方向不得回落**：`abilities → harness` · `abilities → web` · `harness → web`

**两个实现细节**（都是踩过才知道要的）：

1. **跳过纯注释行**：第一版把 javadoc 里"当初 `ChatAgent` 怎么做的"也算命中 ——
   **注释里的历史上下文是有价值的**，不该被这条断言禁止。现在只查代码行。
2. **验证断言真能拦住**：临时插一个 `routeIntent` 探针 → 脚本退出码 1 并指出行号；
   删掉探针 → 退出码 0。**没验证过的断言等于没有。**

### 现在的行为

| 项 | 变化 |
|---|---|
| `POST /api/chat` | 默认（且唯一）走 `AgentTurn`（能力池 → 工具） |
| `POST /api/chat/async` | 同上，提交即返回，进度走会话事件流 |
| `mode` 参数 | 不再需要（传了也被忽略） |
| 历史 | 仍由 `ChatMemory` 记录（正文），与事件流并存 |
| 响应体 | `{"type":"TEXT","text":"..."}` |

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 102 / harness 62 /
app 45 / cli 8 = 747 passed`，0 failure，skip 2。

`bash scripts/check-retired.sh` → `✅ 退场符号与依赖方向均合规`

### 未做（明确记录）

- **`ChatMemory` → `Session` 未合并**：需先给 `SessionStore` 加 `message` 事件（见上）
- **前端未适配**：`web/` 前端仍按旧的 6 种响应类型解析；后端现在只回 `TEXT`。
  **这是这次 cutover 的唯一破坏性变更**，前端要同步改（`DiagnosisStreaming` 分支改成订阅会话事件流）
- **`check-retired.sh` 未接入 CI**：脚本在了，`mvn` 生命周期里还没挂

---

## 补齐画像能力：cutover 的唯一退步项已消（2026-11-05）

前一轮的核对表里有一行红字：**`ChatAgent` 的画像引导（多轮问答状态机）尚未工具化** ——
切到 agent 后用户就无法再设置画像，而画像又被诊断风格与推荐使用。

### 新能力 `profile`（`abilities/profile/ProfileAbility`）

| 工具 | 作用 | 副作用 |
|---|---|---|
| `get_profile` | 读风险承受/期限/风格/资金/单笔上限 | `READ` |
| `setup_profile` | `action=start`（开始或继续）/ `action=answer`（提交一步回答） | **`WRITE`**（会落盘） |

**为什么引导只做一个工具而不是每步一个**：`ProfileGuidanceAgent` 是按 userId 保存进度的
状态机（`ConversationSession`）。若拆成"问风险/问期限/问资金"，模型就得自己记"问到第几步了" ——
而进度本来就在服务端。所以只暴露"开始 / 作答"两个动作，**步进由状态机管**。

### 一层必要的翻译：`ProfileFacts`

`ProfileGuidanceAgent` 返回 6 种响应的 sealed interface（Question / InputRequired /
Clarification / Confirmation / Complete / ExistingProfile / Error），而工具只需要
"一句人话 + 一个明确状态"。这个翻译只能有一份 —— 否则 Web、TUI、agent 各翻一遍必然不一致。

**两处刻意的"不美化"**：
- 未设置画像 → 返回「**未设置**」并给出下一步动作，不是空对象（空对象会让模型以为"有画像但字段都空"）
- 问题必带编号选项（否则用户不知道能答什么）；完成必回显画像（否则用户不知道设成了什么）

### 顺带把 profile 相关代码归位

`ProfileGuidanceAgent` / `UserProfileStore` / `InvestorProfile` / `ConversationSession` /
`StyleMatcher` / `StyleBasedStockPicker` 从 `app` 移到 **`abilities/support/profile/`** ——
它们依赖 `data` 与 `analyst`，位置本就在能力层这一层（与 `PortfolioService` 同理）。
测试随迁 3 个（`app` 的 profile 包已清空）。

### 验证

`ProfileAbilityTest` 7 例（两个工具 / **未设置明说** / **`setup_profile` 必须是 WRITE** /
开始带编号选项 / **answer 缺内容报清楚** / 回答推进状态机 / 元信息完整）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 102 / harness 62 /
app 45 / cli 8 = 747 passed`，0 failure，skip 2。

（abilities 60 → 102：profile 的 5 个测试类随迁过来 + 新增 7 例；app 80 → 45 对应减少。）

### 现在 cutover 的差异清单：无红项

| 维度 | 旧路 | agent 模式 |
|---|---|---|
| 行情/新闻/自选 | ✅ | ✅ |
| 诊股（同一 DAG） | ✅ light 固定 | ✅ 模型选 light/full（更强） |
| 诊断进度 | 前端独立 SSE | 会话事件流（且 TUI 也能看） |
| 中断 | ❌ | ✅ |
| 写操作审批 | ❌ 直接做 | ✅ 闸门 + 会话挂起 |
| **画像引导** | ✅ 状态机 | **✅ 已工具化** |

**下一步可以切默认 mode 了**（`rule` → `agent`），并加 `check-retired.sh` 断言防旧路径复活。

---

## 补上诊断进度：能力上下文带事件出口（2026-11-05）

删掉 shadow 后暴露的唯一真缺口：**agent 模式跑深挖诊断时，2–5 分钟内事件流什么都没有**，
用户看到的就是"卡住"。旧路靠前端订阅独立 SSE（`/api/analysis/{code}/stream`）解决 ——
但那意味着**进度只有网页端拿得到，TUI 拿不到**。

### 设计：出口下放到能力上下文

`AbilityContext` 增加第四个字段 —— 一个**通用事件出口** `EventSink`：

```java
public interface EventSink extends BiConsumer<String, Map<String, Object>> {
    EventSink NOOP = (type, data) -> { };
}
```

只传 `type + data`，**不引 SSE、不引 HTTP** —— runtime 仍然零依赖，能力也不该知道"怎么推"。

### 一条流，不是两条

```
DiagnosisAbility ──(DiagnosisEvent)──> EventSink("diagnosis_node", {...})
                                          ↓
                              SessionRecorder.progress()  ── 写盘 + 广播
                                          ↓
                    会话事件流（Web SSE / TUI / 回放）—— **同一条**
```

**为什么坚持同一条流**：断线续传、seq 续接、回放、埋点全都已在这条流上实现。
新开一条"进度流"就得重做这四样，而且两套流的时间顺序无法对齐。

### 进度与结果必须可区分

进度事件类型是 `diagnosis_node`（载荷只有 code/node/status/label/progress），
业务结果走 `turn_state` 与工具输出 —— **客户端不会把"到 60% 了"误当结论**。
正文不进进度（可能几万字），只发"到哪了"。

### 三处容错

- 进度写失败**不打断诊断**（`SessionRecorder.progress` 吞异常）
- 事件出口为 `NOOP` 时**不产生额外开销**（`progressListener` 先判空）
- 并行/嵌套能力各自发进度，`seq` 仍单调（复用同一计数器，有测试钉住）

### 验证

`TurnProgressTest` 5 例（**进度进会话流** / **进度与结果类型可区分** / **seq 单调唯一** /
**进度写失败不打断任务**（用真实故障：appDir 指向普通文件）/ NOOP 安全）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 60 / harness 62 /
app 80 / cli 8 = 740 passed`，0 failure，skip 2。

### 现在 agent 模式与旧路的差异清单（逐项核对）

| 维度 | 旧路 | agent 模式 | 状态 |
|---|---|---|---|
| 行情/新闻/自选 | ✅ | ✅ | 等价 |
| 诊股（同一个 DAG） | ✅ light 固定 | ✅ 模型选 light/full | **更强** |
| 诊断进度 | 前端独立 SSE | **会话事件流** | ✅ 等价，且 TUI 也能看 |
| 中断 | ❌ | ✅ `/interrupt` | **更强** |
| 需要用户确认的写操作 | ❌ 直接做 | ✅ 闸门 + 会话挂起 | **更强** |

**唯一退步**：`ChatAgent` 的画像引导（多轮问答状态机）尚未工具化 —— cutover 前要补。

---

## 删除 shadow：对照的前提不成立（2026-11-05）

YG 判断："没必要有 shadow，毕竟 agent 模式也可以建立起和原来的 DAG 一样的管线跑诊断。"

**判断成立，而且比我的分析更彻底。** 我上一轮只指出"对诊股类提问 shadow 的基线是占位符"，
但真正的问题是**前提**：shadow 假设存在两条独立管线，而实际上——

> **旧路和新路跑的是同一个 DAG**（`DiagnosisPort` → `AnalyseGraph`）。
> agent 只是把 DAG 变成工具，没有替换它。

所以"新旧对照"测的不是"哪个管线更好"，而是"谁决定跑、跑几档"。而后者不需要 30 条样本证明 ——
模型选路的能力可以直接在真实使用中检验。

### 已删（不只是关掉）

| 项 | 内容 |
|---|---|
| 代码 | `harness/shadow/ShadowRunner`（1 个类 + 1 个测试，7 例） |
| 接线 | `ChatHandlers` 的字段/构造参数/`maybeRun` 调用；`AnalysisModule` 的绑定 |
| 存储 | `AttributionStore` 里的 `shadow_turn` 表定义、索引、`recordShadow`/`shadowCount`/`recentShadow`/`ShadowRun` record |
| 配置 | `SHADOW_ENABLED` / `SHADOW_MAX_PER_DAY` 不再被读取 |

**遗留**：已存在的 SQLite 库里 `shadow_turn` 表还在（只是没人写）。不主动 DROP ——
删数据是不可逆的，交给用户决定。表是纯观察数据，留着不占多少空间。

### 删除 shadow 后，cutover 的依据换成了什么

原计划："`shadowCount ≥ 30` 或线上 2 周 → 切默认 mode"。这条依据随 shadow 一起失效。

**替代依据（更直接）**：让 `mode=agent` 可用并**真实使用**，用三件事判断：
1. 它能不能把旧路能做的事做完（覆盖度）
2. 诊断类提问的**进度是否可见**（下面这条）
3. 出错时是否说清原因（`NO_TOOLS`/`NO_MODEL`/工具失败都已有明确话术）

### 删掉 shadow 后暴露的唯一真缺口：诊断进度

旧路的诊断结论**不在后端** —— 它返回 `"正在诊断 X，请稍候…"` + 一个 `streamUrl`，
由前端订阅 `/api/analysis/{code}/stream` 拿到节点级进度（这也是 cutover 计划里要删
`ChatResponse.diagnosisStreaming` 的原因）。

agent 模式下 `deep_diagnosis` 是**同步等结果**的：2–5 分钟里会话事件流没有任何东西，
用户看到的就是"卡住"。**这是 agent 模式当前唯一不等价于旧路的地方。**

补法已定：让 `AbilityContext` 携带一个**通用事件出口**（`type + data`，不含 SSE 细节），
`DiagnosisAbility` 把 `DiagnosisEvent` 翻译成进度事件，`AgentTurn` 接到
`SessionRecorder`/`SessionHub` —— 前端/TUI 从同一条事件流看进度，与旧路的 SSE 效果等价。

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 60 / harness 57 /
app 80 / cli 8 = 735 passed`，0 failure，skip 2。

（harness 63 → 57：删掉 ShadowRunner 的 7 例，减去 1 处随删除失效的用例。
总数 741 → 735。）

---

## 能力池成为工具的唯一来源：agent 路径接通（2026-11-05）

上一轮的缺口是"`AbilityCatalog` 只有容器绑定与测试在用，真实请求仍走旧规则路由"。
这一轮把 **能力 → 工具 → 真实请求** 接通。

### 新增 `AgentTurn`（harness/agent）

一轮的正文：`catalog.registryFor(AbilityContext(account, market))` → `AgentLoop` 跑 →
返回 `Result(text, awaitingApproval, stop, turns, toolCalls, toolFailures)`。

**三处必须明说的空/缺状态**（否则用户以为"它不会用工具"）：
- 能力池为空 → `NO_TOOLS`：「当前没有可用能力 —— 这是部署问题」
- 未配置 LLM → `NO_MODEL`
- 本轮失败 → 透出原因（不打成"完成"）

### 两个端点都支持 `mode` 选择

| mode | 路径 |
|---|---|
| 缺省 / `rule` | 旧规则路由（`ChatAgent`，8 个 case）—— case 迁完之前它是默认 |
| **`agent`** | **能力池路径**：工具来自 `AbilityCatalog`，与 shadow 实验同一份 |

`POST /api/chat`（同步）与 `POST /api/chat/async`（异步）都支持 —— 不逼调用方二选一。

### 新增 `/api/abilities` 与 `/api/abilities/{id}/tools`

客户端从这里知道"agent 会什么"，**不由前端自己推导**（两处推导必然漂移）。
返回能力 id/名称/说明/何时用 + 每个工具的 `sensitivity` 与 `mayNeedApproval` +
全局 `approvalRequired` 清单（HITL 页直接用）。

### 一个设计错误被测试抓到：用文案匹配判状态

第一版 `AgentTurn` 判断"本轮是否在等用户确认"用的是**在 transcript 里找 "需用户确认"**：

```java
if (m.text() != null && m.text().contains("需用户确认")) awaiting = true;   // ❌
```

而闸门实际文案是"**需要**用户确认"—— 差一个"要"字，`contains` 恒为 false。
**测试直接暴露了它**（`approvalBlockMarksAwaiting` 断言失败）。

修法不是改一个字，而是**换成结构化事实**：`AgentLoop.Outcome` 新增
`approvalsRequested` 计数（由 `ApprovalPolicy` 决策得出），`awaitingApproval()` 读它。

> 文案会改、会本地化、会被拼接；**决策计数不会**。状态判定绝不能建立在文案上 ——
> 因为它失效时没有任何报错，只表现为"该等的没等"，用户下一轮答复接不上。

### 端到端贯通

```
ChatHandlers(mode=agent)
  → TurnRunner（状态收尾 / 心跳 / 取消）
    → AgentTurn（能力池 → 工具注册表）
      → AgentLoop（审批闸：ASK 不执行并计数）
        → Tool → 引擎
  ← Result.awaitingApproval → TurnRunner → 会话 AWAITING_USER
```

**审批等待现在真的落成会话状态**，用户答复后能接上 —— 这是之前"只回一句请询问用户"的切实补强。

### 验证

`AgentTurnTest` 7 例（**工具真来自能力池** / 空池明说 / 无模型明说 /
**审批被拦则等待且工具不执行** / 只读不等待 / 经 `TurnRunner` 跑完回 IDLE /
**审批等待落成 AWAITING_USER**）+ `AbilityRoutesTest` 4 例
（能力与工具清单 / **回测不涉审批** / 未知能力报可选清单 / 单能力含 schema）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 60 / harness 63 /
app 80 / cli 8 = 741 passed`，0 failure，skip 2。

### 未做

- **`rule` 仍是默认 mode**：切默认要等 shadow 数据（`shadowCount ≥ 30` 或线上 2 周）
- **旧 `ChatAgent` 的 8 个 case 未迁到 Tool**：cutover 时才删（含 `check-retired.sh` 断言）
- **`Conversation` 语义未统一**：`ChatMemory` 提供 sessionId，`SessionStore` 提供事件流 ——
  两套还在并存，cutover 时并成一套

---

## 概念定案：Harness(1) → Ability(N) → Tool(M)；Agent 是选择结果（2026-11-05）

YG 判断"harness 和 ability 是 1 对多"，**代码完全支持**。三方对照后定案，并修掉一处层级没贯穿。

### solon-ai 的铁证

`HarnessEngine.java:115-145` —— 一个 harness **直接持有 14 个 talent 字段**：
`codeTalent · todoTalent · taskTalent · generateTalent · clockTalent · webfetchTalent ·
websearchTalent · codeSearchTalent · lspTalent · mcpGatewayTalent · openApiGatewayTalent ·
memoryTalent · terminalTalent · skillTalent`。

而 agent 只是"选了哪些"：`AgentFactory.java:152-245` 遍历 `AgentDefinition.tools`（**工具名清单**），
`switch` 到对应 talent 后 `builder.defaultTalentAdd(...)`。**能力池在 harness 里，agent 定义只写名字。**

一个 talent 提供多个 tool 也坐实了：`bash` 一个入口带出 `bash`/`bash_start`/`bash_wait`/`bash_stop`。

**一个值得学的细节**：`TerminalTalentProxy`（`AgentFactory.java:89-110`）—— 同一个
`TerminalTalent`（8 个工具），不同 agent 只挂**用到的几个**。解决"能力很大、agent 只需一部分"。

### cindy 同一结构

`types.ts:465-475` 的 `getRosterItems(): Array<...>` —— 一个 `CindyGhostsMcpServer`
背后是 **N 个 ghost 的名册**；模型工具面固定 4 个网关。一个 ghost 多个 tool 见 `ghost.json.tools[]`。

**顺带印证了我们的一个设计**：`types.ts:129-131` 写"Host **优先取 whenToUse**，缺省回落 description"
—— cindy 也把"何时用"放在**能力层**。这说明 `Ability.whenToUse()` 的位置是对的。

**一处刻意差异**：solon 是**多工具直挂**，cindy 是**网关收敛**。jujin 现在 16 个工具，直挂合理；
到 30–40 个应学 cindy 收网关。

### 定下来的概念表

| 概念 | 一句话 | 数量关系 |
|---|---|---|
| **Harness** | 决定 agent **怎么跑**（循环/会话/审批/推送/实验），并**持有能力池** | 1 |
| **Ability** | 一个**领域**的完整本事（回测/诊断/组合），有边界、有"何时用" | N（harness 下） |
| **Tool** | 能力对**模型**露出的一个具体动作，有 schema / 副作用 / 成本 | M（ability 下） |
| **Agent** | 从能力池里**选**出的组合 —— 不是容器，是**选择结果** | M:N with Ability |

### 修掉一处层级没贯穿（真 bug）

`ShadowRunner` 原来**硬编码 `new MarketAbility(...)`**：

```java
private final MarketAbility tools;   // 对照实验只能看"行情"这一类工具
```

后果：shadow 实验能用的工具被写死，"agent 比规则路由强还是弱"这个结论**在工具不全时没有意义** ——
而它正是 cutover 的判据。

**已修正**：
1. `AbilityCatalog` 从 abilities 模块移到 **`harness/ability/`** —— 能力池属于外壳层
   （harness → abilities 是允许方向；solon 的 `HarnessEngine` 也是持有 talent）
2. `ShadowRunner` 改为依赖 `AbilityCatalog`，取全量能力
3. 层级测试 `AbilityHierarchyTest` 跟着移到 harness

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 60 / harness 56 /
app 76 / cli 8 = 730 passed`，0 failure，skip 1。

（abilities 从 68 → 60，harness 48 → 56：层级测试随目录迁移，总数不变。）

### 未做

- **per-agent 工具子集**（solon 的 `TerminalTalentProxy`）：现在能力全量暴露给所有场景。
  需要时再加，判据是"某个能力的一部分工具在 A 场景明确不该出现"
- **`AbilityCatalog` 尚未被 web/TUI 使用**：下一轮应让它成为工具装配的唯一来源

---

## 层级成型：`Ability`（能力）→ `Tool`（工具）（2026-11-05）

YG 指出："原有量化回测框架也是一个 ability —— agent 有了这个 ability 所以能做回测，
ability 下有各种 tools，这样层级就出来了。"

**这条判断暴露了一个真实缺口**：`jujin-agent-quant` 的回测框架有 78 个类 / 166 个测试 /
完整引擎与指标，但 **agent 从来不能回测** —— 因为我的模型里没有"能力"这一层，框架无处可挂。

### 类型重构（第三次改名的理由，这次是对的）

| 之前 | 之后 | 判据 |
|---|---|---|
| `Ability`（name/schema/invoke 单一工具） | **`Tool`** | 能力对模型露出的**一个具体动作** |
| ——（缺） | **`Ability`**（id/name/description/whenToUse/toolsFor(ctx)） | 一个**领域**的完整本事 |

**为什么工具按上下文生成**（`toolsFor(AbilityContext)` 而非构造时固定）：
工具闭包要捕获账户与市场（改自选只作用于该账户分区、诊断只跑该市场）。
让能力单例复用、工具按请求生成，才同时满足"不重复构造"与"账户隔离"。

**`AbilityContext` 只放三样**（accountId / accountName / market）且都是值类型 ——
runtime 是最底层，不该知道账户体系长什么样。

### 新增 `BacktestAbility`（本轮的收益）

| 工具 | 作用 |
|---|---|
| `list_strategies` | 列出策略 id/名称/建议持仓天数/基准/因子权重 |
| `get_backtest_capacity` | 报告能力边界：策略数、持仓周期范围、基准、费率口径、**已知限制** |

**刻意没做 `run_backtest`**（理由写进类注释）：它要装配策略插件 + 信号源 + 费用模型 +
组合管理 + 行情预载五样（web 层那段约 60 行），且一次回测是**分钟级**任务 ——
必须走**异步 + 事件流**（`AsyncTurns` 已有），而不是让工具调用阻塞几分钟。
**分开做，避免把"能查"的能力做成"会假死"的能力。**

两个工具都是 `READ`：回测只读历史数据、不改状态。**跑得慢是成本问题（CostTier），
与"要不要用户点头"（Sensitivity）是两件事。**

### `AbilityCatalog`：层级在这里成型

```
AbilityCatalog（全部能力，单例）
  └── AbilityContext（账户 + 市场）
        └── ToolRegistry（本次请求的工具平表 + 「工具→能力」归属）
```

`ToolRegistry` 新增 `registerAbility/abilityOf/toolsByAbility` ——
**"这个工具是谁装进来的"必须可查**，不能靠名字前缀猜（UI 分组、埋点、排障都要它）。

### 过程中踩的坑（级联替换）

批量改名时 `MarketAbilities → MarketAbility → MarketTool` 三连级联：
先替换长名再替换短名，导致 `Ability` 规则把刚生成的 `MarketAbility` 又吃成了 `MarketTool`。
**教训**：批量改名必须一次性在一个 pass 里用词边界正则做过，或者按"新名不含旧名子串"排序。

### 验证

`AbilityHierarchyTest` 8 例（**七个能力含 backtest** / **回测能力暴露其工具** /
**每个工具恰好属于一个能力** / 工具按上下文生成且同名 / 元信息完整 /
describe 报工具数 / 副作用可跨能力查询 / **回测工具都只读**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 68 / harness 48 /
app 76 / cli 8 = 730 passed`，0 failure，skip 2。

### 未做

- **`run_backtest` 未做**（见上，需异步化）
- **`AbilityCatalog` 尚未被 web/TUI 使用**：现在只有容器绑定与测试在用。
  下一步应让 `/api/sessions` 或新端点返回"能力清单"，并让 `ChatHandlers` 从 catalog 取工具
  —— 那时层级才真正贯穿到运行路径
- **旧 6 个能力类仍保留 `registerInto/registryFor` 兼容方法**：它们的调用方（web handlers）
  还没切到 catalog；切完再删

---

## 模块切分：7 → 9 个 Maven 模块（2026-11-05）

上一轮只做了**包级**重组，模块级明确写着"刻意未拆"。这一轮把它做完 —— 但**先量阻塞再动手**。

### 抽模块前的事实核查（不猜）

| 检查 | 结果 | 含义 |
|---|---|---|
| `abilities/` 引用 app 自己的包 | **1 处** | 只卡在 `PortfolioService` |
| `harness/` 引用 app 自己的包 | **0 处** | 可直接抽出 |

### 新增两个模块

| 模块 | 内容 |
|---|---|
| **`jujin-agent-abilities`** | `abilities/{market,web,document,report,diagnosis,portfolio}`（12 工具）+ `support/portfolio/PortfolioService` |
| **`jujin-agent-harness`** | `loop/{TurnRunner,AsyncTurns}` · `session/SessionHub` · `approval/ApprovalGrants` · `shadow/ShadowRunner` · `script/ScriptAbility` |

### `PortfolioService` 为什么跟着能力层走（而不是下沉到 data）

它**同时**需要 `data`（存储）+ `quant`（费用口径）+ `analyst`（诊断结论）。
下沉到 data 会让 data 依赖 analyst/quant → **成环**。
而 data/quant/analyst 都不能依赖 analyst 之上的东西 —— 所以它的自然位置就是能力层。

包名分开放（`abilities.*` vs `support.*`）：
前者**对模型**暴露（有 name/schema/invoke），后者**对内部**暴露（工具与 web 共用，模型看不到）。
合并会让人以为"改这里就是改 agent 的能力"。

**拆分信号已写进 `support/package-info.java`**：服务超过 ~5 个或形成内聚子系统时抽
`jujin-agent-portfolio`。现在只有一个，为一个类开模块不划算。

### 测试归属的一处修正

`SessionRoutesTest` 移到 harness 后编译失败（它 import `web.handler.SessionHandlers`）——
**它本来就不该进 harness**：测的是 HTTP 路由契约，不是 harness 内部。已挪回 app。

### 依赖方向已实测断言

```
runtime ← data/quant/analyst/script ← abilities ← harness ← app/web
```

| 自查 | 结果 |
|---|---|
| `abilities` → `harness` | **0** |
| `abilities` → `web`/`app` | **0** |
| `harness` → `web` | **0** |

唯一一处"引用"曾是 `abilities/package-info.java` 的 `@link` 指向 harness ——
**下层 javadoc 反向链上层**会让 javadoc 工具依赖未编译的上层，已改为纯文本。

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`runtime 42 / data 251 / quant 166 / script 18 / analyst 53 / abilities 60 / harness 48 /
app 76 / cli 8 = 722 passed`，0 failure，skip 2。

**总数与切分前完全一致（722）** —— 纯结构移动零行为改动。

### 未做（明确记录）

- `NodeAttributionInterceptor` 仍在 analyst（依赖 `AnalyseGraph`/`KEY`，移出去会反向依赖图细节）
- `AttributionStore` 留在 data（它是存储，正确）
- **`app` 仍是伞形**（HTTP + IoC + chat/profile/scheduler）：`ChatAgent` 被 web 直接调用，耦合较多，先不动
- **CI 断言未落成脚本**：依赖方向现在靠人工 grep，应写成 `scripts/check-layers.sh`

---

## 异步一轮 + 中断 + 会话级授权（2026-11-05）

补掉那个把三件事一起堵死的缺口：**`POST /api/chat` 同步阻塞**。

### 为什么必须异步（三样东西一起失去）

| 失去什么 | 具体后果 |
|---|---|
| 看得见进度 | 深挖诊断 2–5 分钟，用户只能干等，**看起来像卡死** |
| 连接活得下来 | 代理/CDN 空闲超时会先断开，响应再也到不了 |
| 能中断 | 客户端没有"停下"的通道 —— Ctrl-C 只能杀进程 |

### 三条新路由

| 路由 | 行为 |
|---|---|
| `POST /api/chat/async` | **提交即返回 202**，带 `sessionId` 与 `eventsPath`；忙时 429 + 原因 |
| `POST /api/sessions/{id}/interrupt` | 请求中止；返回 `wasRunning`（当时在不在跑） |
| `POST /api/sessions/{id}/approvals` | 会话级授权：`{tool, granted}` |

**`POST /api/chat` 保留**（同步、一次性结果）—— 不为了统一而破坏现有调用方；
新老共存，让前端自己选。

### `AsyncTurns` 的三条取舍

1. **提交即返回**，进度走**已有的** `/api/sessions/{id}/events` —— 不新发明一套进度协议。
2. **并发有界（2 跑 / 8 排队），满了直接拒** —— 排队会让用户"点了没反应、几十秒后才开始"，
   比明确报忙更糟。拒绝返回 **429**（可重试）而不是 500（像是错误）。
3. **同一会话不许并行** —— 两轮并行会把上下文搅乱；重复提交明确拒并说清"已有任务在跑"。

### `ApprovalGrants`：授权的作用域是**会话**，不是账户

- **不落盘**：重启后重新问一遍是**正确**的保守行为 —— 持久化授权会让
  "我什么时候允许过它写盘"变成查不清的问题。
- **按会话而非账户**：账户是长期的数据分区，会话是一次具体任务。
  用户同意"存这份报告"不意味着以后所有会话都能自己存。
- **`ApprovalPolicy.withGrants(base, grantCheck)` 用函数而不是集合**：
  这样 `runtime` 不依赖 `harness` 的 `ApprovalGrants`（依赖方向 harness → runtime 不许反过来）。

### 一句要说清的话

**HITL 仍然不是"暂停-恢复"**。本轮做到的形态是：闸门拒绝执行 → 回灌"需用户确认" →
用户答复 → 授权后**下一次调用**放行。真正的"服务到一半停下等你"需要 turn 级挂起/恢复
（回放式 memo），那是后续项 —— 不在这一轮冒称已做。

### 验证

`AsyncTurnsTest` 6 例（**提交立刻返回**（断言 <500ms）/ **同会话重复提交被拒** /
**并发满时明确报忙** / 中断委托 / **任务失败不毒化线程池** / 缺会话 id 拒绝）
+ `ApprovalGrantsTest` 7 例（授权后放行 / **不跨会话泄漏** / 撤销恢复询问 /
列表排序 / null spec 仍拒绝 / clear / 空输入忽略）。

全 reactor `mvn -o test` BUILD SUCCESS；
`data 251 / runtime 42 / quant 166 / script 18 / analyst 53 / app 184 / cli 8 = 722 passed`，0 failure，skip 2。

---

## `Ability` 补齐两个面：`whenToUse` + `sensitivity`（2026-11-05）

对照 solon-ai 的 `Talent.getInstruction` / `TalentMetadata.sensitive` 与 cindy 的
`whenToUse` / setup 要求，补上我们缺的两样 —— 并**不是照抄，而是各加了理由**。

### 一、`whenToUse`：把"何时用"从 description 里分出来

| 字段 | 回答 | 读者 |
|---|---|---|
| `description` | 我**干什么** | 模型选工具（要短、要具体） |
| `whenToUse` | 什么场景**想起我** | 编排/分层（要准，如"价格问题先 get_quote"） |

**合成只发生在一处**：`ToolSpec.modelDescription()` 把 whenToUse 拼进 description。
理由：OpenAI 兼容协议的 function 只有 `name/description/parameters` 三个位置，
**多写的字段会被上游静默忽略**（等于白写）—— 所以内部保持两个字段，线上合成一句话。

### 二、`sensitivity`：审批依据，与成本**正交**

| 等级 | 判据（能否撤销） | 例子 |
|---|---|---|
| `READ` | 错了重查即可 | 查行情、搜新闻、读文件、算组合风险、**生成报告草稿（仅内存）** |
| `NETWORK` | **发出去就收不回**（对方已看到查询内容） | web_fetch、web_search |
| `WRITE` | 改动本地持久状态，错了要人修 | 改自选、存档报告 |

**为什么必须与 `CostTier` 分开**（这条是本轮最关键的判断）：
`deep_diagnosis(full)` 烧 27 次 LLM 调用但**是只读的**；`add_to_watchlist` 很便宜但**要审批**。
混成一个字段必然有一边判错 —— 而且错的方向正好是反的：
"贵的只读工具被要求审批，便宜的写盘工具被放行"。

### 三、`ApprovalPolicy`：`DENY > ALLOW > ASK`

顺序即优先级（借 soloncode 的三元组）：若"询问"优先于"放行"，用户会被一堆本可自动完成的
只读操作打断。三档预设：`permissive()`（本地单用户默认）/ `confirmWrites()` / `readOnly()`，
外加 `requireConfirmFor(name)` 逐工具收紧（**改策略不改声明** —— 副作用是事实，不该为运营需要改它）。

**闸门在 `AgentLoop` 里，位置是"执行之前"**：被问/被拒的工具**绝不产生副作用**，
并回灌"**本次未执行**"—— 说清状态，模型才不会以为已经做了。

### 四、被测试抓到的一处语义越界

第一版闸门把**未知工具名**也送进策略判定，于是 `searchNwes`（拼错）被回成
"策略拒绝…副作用等级 未知"，而不是"未知工具 + 可用名单"。
**这会把模型导向错的修法**（它以为是权限问题，于是换个说法再试，而不是改名字）。
已改为：未知名字**不走审批闸**，交给注册表的 `UnknownAbilityException` 处理。

### 五、12 个真实工具的声明已如实标注

- **WRITE 三个**：`add_to_watchlist` / `remove_from_watchlist` / `save_report`
- **NETWORK 两个**：`web_fetch` / `web_search`
- **READ 其余**（含 `deep_diagnosis`、`portfolio_risk`、`holding_review`、`write_report`）
- 16 个工具全部写了 `whenToUse`

### 验证

`ApprovalTest` 11 例（默认保守 / spec 带两个新字段 / **whenToUse 必须拼进说明** /
三档策略各自判定 / **逐工具收紧覆盖等级** / null 拒绝 / **ASK 不执行且说清未执行** /
DENY 不执行且说原因 / ALLOW 照常执行）+ `AbilityDeclarationsTest` 4 例
（**有副作用的恰好是这 5 个** / WRITE·NETWORK 分组 / 每个都有说明与 schema / **16 个都写了何时用**）。

全 reactor `mvn -o test` BUILD SUCCESS；
`data 251 / runtime 42 / quant 166 / script 18 / analyst 53 / app 171 / cli 8 = 709 passed`，0 failure，skip 2。

### 未做

- **HITL 的往返流程**（用户答复"同意/拒绝"后继续那一轮）未做：需要 turn 级挂起 + 恢复，
  而 `POST /api/chat` 目前同步阻塞 —— 与"chat 异步化"是同一块，合并做才有意义。
  本轮只到"闸门 + 判定 + 清单"这一层。

---

## 命名：`Talent` → `Ability`（2026-11-05）

YG 提问"用 ability 命名是不是更合理"。**是**，而且理由不是口味，是**项目内已有词义冲突**。

### 决定性证据

`ResearchManager` 里 **`Talent`（工具包）与 `Analyst`（角色）同时出现**：

```java
private com.jujin.agent.runtime.TalentRegistry toolsFor(...)   // 工具包
private static com.jujin.agent.runtime.Talent talent(...)      // 工厂
for (var a : AnalystRegistry.ALL) { ... }                     // 角色
```

而 jujin 有 **7 位分析师角色**（`AnalystMarket` / `AnalystFundamentals` / `AnalystNews` / …）。
"talent" 的字面意思（人才）恰好更该指这些 Analyst —— **同一个词在同一个文件里指两件事**。

### 逐个候选为什么不是它

| 候选 | 否决理由 |
|---|---|
| `Talent` | 撞 jujin 自己的 persona（7 位分析师）；且借自 solon-ai，我们不是 solon |
| `Capability` | 撞**安全领域的 capability model**（能力令牌）—— jujin 正要上 HITL 审批，一词两义最危险；cindy 的 `appCapabilities.ts` 也已指"应用权限" |
| `Skill` | Anthropic Agent Skills 已成事实标准，且 **cindy 的 `skill` = 纯说明无工具**（`SKILL.md`），语义已被占用 |
| `Toolset` / `Toolkit` | 丢掉了"何时用 / 敏感标记"那一半语义，退化成"工具集合" |
| **`Ability`** | ✅ 语义准（能力）、无冲突、中文直接对"能力" |

### 执行范围（一次到底，不留半改状态）

| 项 | 结果 |
|---|---|
| 接口 | `Talent` → `Ability` |
| 注册表 | `TalentRegistry` → `AbilityRegistry` |
| 异常 | `UnknownTalentException` / `MissingTalentArgsException` / `TalentFailedException` → `Ability*` |
| 包 | `com.jujin.agent.talents.*` → `com.jujin.agent.abilities.*`（6 个子域保持） |
| 类 | `MarketTalents`/`WebTalents`/… → `*Abilities`；`ScriptTalent` → `ScriptAbility` |
| 方法/变量/注释 | `talent(...)` 工厂、`talent` 参数名、日志文案、测试方法名全部同步 |

**代码侧 `grep -rn "talent"` 现在为 0。**

### 验证

全 reactor `mvn -o test` BUILD SUCCESS；
`data 251 / runtime 31 / quant 166 / script 18 / analyst 53 / app 167 / cli 8 = 694 passed`，
0 failure，skip 2（与改名前完全一致 —— 纯改名零行为改动）。

### 未做

- **`{@code Talent}` 出现在 8 个历史文档里**：`jujin-agent-talent-vs-ghost.md` 这个文件名
  保留（它的主题就是探讨"talent 对应 ghost"，改名会毁掉可读性）；其余文档按需在下次改动时顺手对齐，
  **不做无差别替换** —— 历史 CHANGELOG 条目描述的是当时状态，改写它等于篡改记录。

---

## `harness/loop`：`TurnRunner` —— 一轮的执行保证（2026-11-05）

把"开始 / 结束 / 挂起 / 心跳 / 取消"从 `ChatHandlers` 里收拢到一处。

### 它解决四个此前散落的问题（每个都是真实故障形态）

| 问题 | 散在 handler 时的后果 |
|---|---|
| **状态收尾** | turn body 抛异常 → 状态永久停在 `RUNNING`：**前端转圈不停**，下次进来还以为上一轮没结束 |
| **长任务心跳** | 深挖诊断跑 2–5 分钟无事件 → `live` 在第 60 秒变 false，**正在跑的会话显示成"空闲"** |
| **挂起语义** | 问用户"要不要存档"后仍标记结束 → 用户下一轮回答时**接不上那件事** |
| **取消** | Ctrl-C 只能杀进程，没有"这一轮停下"的概念 |

### 一条硬保证

> **`run()` 返回时，turn 状态一定不是 `RUNNING`**（要么 IDLE，要么 AWAITING_USER）。

所有异常路径都收敛到 `finally`。这是"前端永远转圈"这个 bug 类的根治点。

### 两处刻意的取舍

- **`SessionRecorder` 补了显式 `heartbeat()`**：心跳与事件是两件事。只靠"有事件才心跳"，
  长任务必然在第 60 秒被判死。心跳间隔 15s，远小于 60s 过期阈值。
- **失败时即使判定了挂起，也不挂起**：那一轮没成功，谈不上"等用户答复"。
  否则用户会看到一个"在等你回答"的会话，而实际上什么都没生成。

### handler 变薄

```java
String sessionId = chatAgent.memory().sessionOfUser(userId);
var result = turns.run(userId, sessionId, turnCtx -> chatAgent.chat(userId, message), null);
if (!result.ok()) throw new RuntimeException("这一轮执行失败：" + result.error());
```

原来那几行手写的 `new SessionRecorder(...)` / `beginTurn()` / `endTurn()` 全部消失 ——
**handler 只负责"取参数、跑这一轮、回响应"**。

### 验证

`TurnRunnerTest` 11 例（成功回 IDLE / **失败也回 IDLE** / 挂起保留并跨进程存活 /
非挂起回 IDLE / **失败覆盖挂起** / 取消对 body 可见 / **取消标记跨轮清理** /
取消空会话无害 / 开始与结束各一条 `turn_state` 事件 / 执行期间 live / ctx 暴露 id）。

全 reactor `mvn -o test` BUILD SUCCESS；
`data 251 / runtime 31 / quant 166 / script 18 / analyst 53 / app 167 / cli 8 = 694 passed`，0 failure，skip 2。

### 未做（记录）

- **`interrupt` 的路由未挂**：`TurnRunner.cancel(sessionId)` 有了，但还缺
  `POST /api/sessions/{id}/interrupt` —— 需要与"chat 异步化"一起做才有意义
  （现在 `POST /api/chat` 是同步阻塞，客户端根本没机会发中断）

---

## 结构：明确 `talents`（能力）与 `harness`（外壳）两层（2026-11-05）

YG 指出："之前的包体结构并不是真正的 agent 方向"。先读参考实现，再动结构。

### 读到的权威划分（不是印象）

`/Users/apple/Projects/solon-ai` 把两个概念做成**两个模块**：

| 模块 | 实测内容 |
|---|---|
| `solon-ai-talents/` | 17 个子模块按能力域切：`talent-web`（WebsearchTalent/WebfetchTalent）· `talent-file`（FileReadWriteTalent/ZipTalent）· `talent-pdf` · `talent-lucene` · `talent-text2sql` · `talent-memory` · `talent-code` · `talent-sys` … |
| `solon-ai-harness/` | `input/`（解析/命令分发/附件）· `hitl/`（WriteToolStrategy/BashToolStrategy/WebToolStrategy）· `runtime/`（ErrorClassifier/RoundResult/ExecutionBridge）· `agent/`（AgentFactory/TaskDispatcher/TaskTalent）· `session/`（interrupt/queue/steer/goal）· `permission/` · `channel/` · `command/` |

**一个反直觉点**：`AbsTalent` 用 `MethodToolProvider` 把**同类方法一起**暴露成多个工具
（`toolMap`/`tools0`）—— 所以"一个 talent 类 = 一组同域工具"，不是"一个 talent 一个工具"。
cindy 侧对应形态是每个 MCP 服务的 `*ToolRegistry.ts`（声明）+ `*McpServer.ts`（宿主），同构。

### 判据

> **能独立完成一件事、被模型用参数调用、返回数据** → `talents`
> **决定"怎么跑"：谁批准、跑多久、出错怎么算、会话怎么存、事件怎么推、实验怎么对照** → `harness`

按此检验，`com.jujin.agent.talents` 里原来有 **2 个不是工具**：

| 类 | 判定 | 理由 |
|---|---|---|
| `ShadowRunner` | **harness** | 模型**不调用**它；它决定"同一句输入跑两条路并记录差异" —— 实验机制 |
| `ScriptTalent`（run_script） | **harness 桥** | 模型调它，但它的作用是"把别的工具串起来" —— 执行机制而非能力 |

把它们和 `get_quote` 放在同一个包，会让"**能力清单**"这个概念失真，也会让人误以为
新增能力必须去一个叫 talents 的目录里找。

### 已执行（本轮实测绿）

```
agent/
├── harness/                    ← 外壳层（新增）
│   ├── package-info.java       判据与依赖方向写进代码
│   ├── shadow/ShadowRunner
│   ├── script/ScriptTalent
│   └── session/SessionHub
└── talents/                    ← 能力层（按域分包）
    ├── package-info.java       工具清单表 + 纪律
    ├── market/MarketTalents    （原 LightTalents，改名对齐域）
    ├── web/WebTalents
    ├── document/DocumentTalents
    ├── report/ReportTalents
    ├── diagnosis/DiagnosisTalents
    └── portfolio/PortfolioTalents
```

**依赖方向**：`runtime ← domain ← talents ← harness ← web`。
`talents` 包内不得出现 `harness`、`web` 的引用（已自查，仅 javadoc 提及）。

### 一个刻意的克制：**没有立刻拆 Maven 模块**

solon-ai 是拆模块的，但那是**边界已经稳定**之后的结果。jujin 刚刚才分清哪 6 个是 tool，
现在拆模块会把还没想清的边界**冻结成编译期依赖**。所以先用**包 + package-info + CI 断言**
固定判据，跑一段时间没有越界再拆。

### 记录未做（避免"看起来结束了"）

- **未拆 Maven 模块**（理由如上）
- **`NodeAttributionInterceptor` 仍在 analyst**：它依赖 `AnalyseGraph` 与 `KEY`，
  移到 harness 会让 harness 反向依赖 analyst 的图细节；等 DAG 工具化时一起看
- **`AttributionStore` 留在 data**：它是存储（正确）；拦截器才属 harness

**验证**：全 reactor `mvn -o test` BUILD SUCCESS；
`data 251 / runtime 31 / quant 166 / script 18 / analyst 53 / app 156 / cli 8 = 683 passed`，0 failure，skip 2。
（结构重组零行为改动 —— 测试数与重组前一致。）

---

## TUI 定位明确 + 退场旧 CLI + SSE 客户端（2026-11-05）

### 定位（YG 指令）

**TUI 是 fallback，主交互在 Web。** 已写 ADR：`jujin-agent-tui-positioning.md`。

抽象只有两样东西，不发明第三样：
1. **HTTP API**（REST + SSE 端点）
2. **`EventProtocol.Envelope`**（v1：`v/seq/type/at/data`）

TUI 只允许依赖这两样 + 一个"把 Envelope 渲染成字符"的渲染器。三条硬约束：
**TUI 能做的事 ⊆ Web API 能做的事** · **TUI 不持有业务状态**（只记渲染到哪个 seq）·
**服务不可用时 TUI 要能说清"后端没起来"**（fallback 的第一职责就是诊断后端）。

验收方式是 CI 断言：`jujin-agent-cli` 里不得出现 `com.jujin.agent.data.db` / `quant.risk` 等符号。

### 一个重要发现

**"CLI 是 HTTP 客户端"本来就是本项目既有架构** —— 旧 CLI 2,289 行全部经 `TUI_API_URL` 打本地后端，
`ApiClient` 691 行是它的类型化客户端。所以 TUI 当 HTTP 客户端不是新引入一层，
而是**沿用既有形态**（把"一次性命令"换成"持续交互"）。

### 旧 CLI 整体清理（按 YG 决定）

**过程**：我先删了旧 CLI → 被指出后恢复 → **现在按 YG 明确决定再次清理**。
这次是决策，不是我的推断 —— 结论相同，但**依据不同**，值得记下来。

**保留的技术判断**：旧 CLI（一次性命令）与 TUI 不是一回事 ——
前者服务机器（管道/cron/CI），后者服务人（常驻交互）。这条判断没错。

**YG 的决定**：有 TUI 之后不需要旧 CLI，自动化改由「API + 脚本」承担。
这是**产品取舍**，只有你能做；技术判断只说明"两者不同"，不说明"都必须留"。

**已清理**：旧 CLI 入口（2,289 行）+ `ApiClient.java`（701 行，**只被旧 CLI 使用**）+
旧 CLI 依赖 + 入口 `mainClass` + shade 打包配置 + 陈旧的 `dependency-reduced-pom.xml`。

```
cli 模块：2,983 行 → 222 行（+92 行测试）
  CliConfig            52  后端地址 + 共享连接池（单一来源）
  SessionEventClient  170  事件流客户端，TUI 拿进度的唯一途径
```

**将来若要恢复自动化**：`git log` 有全部历史；更干净的路是
`SessionEventClient` + 少量脚本（与 TUI 共用同一客户端库），而不是把 37 个命令写回来。

### 新增 `SessionEventClient`（170 行）

现有 `ApiClient` **没有流式能力** —— 而 agent 一次回复可能十几步（思考/工具/再思考），
憋到结束才显示等于"卡住"，用户会以为程序挂了。

- 调**同一个端点** `GET /api/sessions/{id}/events?after=N`，解析**同一个 Envelope** ——
  所以这个类同时是 TUI 的进度通道**与 Web API 的完整性验证**
- **续传靠 seq**：把最后收到的 seq 回传给调用方，断线带 `after=` 重连即可，无需本地游标文件
- **不认识业务语义**：只解析帧。"这个事件意味着要不要加仓"不属于客户端
- 坏帧返回 `null` 跳过（一帧坏了不该断整条流）；`resync` 帧被识别（客户端据此重连而不是干等）

**验证**：`SessionEventClientTest` 8 例（完整信封 / **缺字段容错** / 缺 type 不崩 /
**坏帧返回 null** / **识别 resync** / 正常事件非 resync / **data 是 Plain Map**（同一个 JsonObject 坑）/
默认选项）。全 reactor `mvn -o test` BUILD SUCCESS；
`data 251 / runtime 31 / quant 166 / script 18 / analyst 53 / app 156 / cli 8 = 683 passed`，0 failure，skip 2。

**下一步**：TUI 输入层（JLine 3.30.9 已确认本地可用）—— 但它只做三件事：
读输入、发请求、渲染 Envelope。

---

## Phase 2：SSE 路由上线 + `SendMessage` 接上会话（2026-11-05）

两条路由挂上 HTTP：

| 路由 | 作用 |
|---|---|
| `GET /api/sessions/{id}/events?after=N` | 会话事件流（SSE）：先回放 `after` 之后，再接直播 |
| `GET /api/sessions` | 会话列表，**三态分开给**（`exists`/`visible`/`live` + `turnState`） |

**会话不存在时不假装空流** —— 直接报"会话不存在"。给空流会让前端显示"暂无进度"，
而实际是"这个会话没了"，两种情况的用户动作完全不同。

**`after` 非法直接 400** —— 静默当作 0 会导致客户端以为自己没收到任何事件，
于是把整段历史重放一遍（重复内容比报错更难排查）。

**列表里三态分开返回，不由前端推导** —— 推导逻辑一旦在前端复制一份，两处就会漂移。

**`SendMessage` 接上记录器 + 总线**：`beginTurn()` → 旧路径执行 → `endTurn()`，
事件旁路写盘并广播。会话 id 沿用 `ChatMemory.sessionOfUser` 的语义（一个账户一个 session），
**只为它补上事件流与三态** —— 这一步不改变用户可见行为。

**测试写法上的一处修正**：`HttpContext` 成员多，手写实现第一次就漏了 `setMaxBodySize`
与 `setHeader` 的签名。改用**动态代理只拦 `pathVar`/`queryParam`/`sendJson`**，
其余走默认值 —— 路由契约测试不该被接口膨胀拖住。

**"有人订阅 ≠ 有实体在跑"有测试钉住**：订阅会话不会让它变成 `live`，
`live` 只由心跳决定。否则前端一打开列表，所有看过的会话都显示"活跃"。

**验证**：`SessionRoutesTest` 5 例（**未知会话报不存在** / **非法 after 报 400** /
**三态分开返回** / 空列表 / **订阅不改变 live**）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 251 / runtime 31 / quant 166 / script 18 /
analyst 53 / app 156 = 675 passed`，0 failure，skip 2。

**下一步**：Phase 2 剩下的大项是 **TUI**（6 周）与 **cutover**（0.5 周，依赖 shadow 数据）。
TUI 需要先确认用哪套终端库 —— 本机离线，JLine 是否可用要先查仓库。

---

## Phase 2：`SessionHub` —— 事件流推到 SSE（2026-11-05）

**先回放再实时**：订阅时先补发 `after` 之后的历史，再接上直播。"断线重连"与"首次打开"
共用一条代码路径 —— 客户端只需记住自己收到的最大 `seq`。

**SSE 帧的 `id` 用 seq** —— 这正是 `EventSource` 的 `Last-Event-ID` 续传机制，
不需要额外的握手协议。

**慢消费者的取舍：宁可断开，不可悄悄少一条。** 每个订阅者有 256 条有界缓冲；
溢出时**不丢中间事件**（丢了客户端会以为一切正常，实际少了步骤），而是发一条 `resync`
然后关闭连接 —— 客户端带着自己的 seq 重连即可拿全。

**用 `Flow.Publisher` 而不是自己写 SSE 循环**：framework 的 `SseEmitter.from(Publisher)`
已封装心跳、分片写、异常关闭；自己写等于重踩它踩过的坑。

**测试抓到两个真问题**：

1. **直播事件卡在缓冲里** —— `push()` 入队后没有主动排空，只等下游 `request()`：
   而已经 `request(Long.MAX_VALUE)` 的订阅者**永远不会被再唤醒**。
   → 入队后必须 `drain()`。
2. **无视 `request(n)` 就是假的有界** —— 修好上一条后变成无脑推送，慢消费者测试再也模拟不出来。
   而 `SseEmitter` 是按需请求的；无视需求猛推，等于把"有界缓冲"搬到了看不见的地方。
   → 加需求计数，只在 `demand > 0` 时下发。

第 2 条是这一轮最重要的认知：**尊重 backpressure 不是礼节，是让"有界"名副其实**。

**"先写盘后广播"的顺序是刻意的**：先推后写会出现"客户端看到了但文件里没有"，
重连时那条事件就永久丢了。`SessionRecorder` 的广播钩子只在写成功后触发（有测试钉住）。

**验证**：`SessionHubTest` 8 例（**回放后接直播** / **按 seq 续传不重复** / 多订阅者都收到 /
取消即停 / **溢出发 resync 并关闭** / SSE id = seq / **记录器先写后播** / 无订阅者无害）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 251 / runtime 31 / quant 166 / script 18 /
analyst 53 / app 151 = 670 passed`，0 failure，skip 2。

**下一步**：把 SSE 路由挂到 HTTP（`GET /api/sessions/:id/events?after=N`），
然后把 `SendMessage` 接上记录器 + 总线 —— 那之后前端就能看到实时进度。

---

## Phase 2：`SessionRecorder` —— 循环接到会话上（2026-11-05）

**一件小事背后是三个具体问题**：

| 问题 | 做法 | 不这么做会怎样 |
|---|---|---|
| **seq 续接** | 恢复会话时序号从上次最大值接着走 | 重连方按 seq 判断"我漏了没有"会**永远判断错**（新事件看起来是旧的） |
| **状态与事件同源** | `turn_state` 是事件流里的一行，不是另一个字段 | 挂起态没法被回放 |
| **心跳只在有事件时打** | 空闲会话不显得"活着" | `live` 变成"进程还在"的同义词，失去意义 |

**`awaiting_user` 的完整生命周期打通了**：`beginTurn()` → `awaitUser()` → **跨进程存活** →
`resume()`。这正是 `write_report` 需要的支撑 —— 现在它不再只是"回一句请询问用户"。

**不做的事**：记录器**不猜**哪个工具会导致挂起。挂起是调用方的显式决定（`awaitUser()`）——
让记录器去猜"这次响应是不是在问用户"必然猜错。

**测试抓到一个真并发 bug**：`append` 原本用"忽略 seq ≤ lastSeq"去重，并发下事件会**乱序到达**
（线程 A 拿 100、B 拿 101，B 先写），那条判断把先拿号的 100 丢掉 —— **180 条只剩 151 条**。
去重必须按"这个 seq 是否已写过"精确匹配，而不是"比最大值小"。改为内存 seq 集合（首次接触会话时从文件装载）。

**这也是"去重"与"排序"必须分开的证据**：写入侧容忍乱序（靠集合去重），读取侧统一按 seq 排序。

**验证**：`SessionRecorderTest` 8 例（事件单调写入 / **恢复时 seq 续接不重号** /
turn 状态迁移 / **挂起跨进程存活并可恢复** / 状态事件可回放 / **记录失败不抛**（用真实故障：
把 appDir 指到一个普通文件）/ **并发下 seq 唯一** / 心跳只在活动时）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 251 / runtime 31 / quant 166 / script 18 / analyst 53 / app 143 = 662 passed`，0 failure，skip 2。

**顺手清掉**：`SessionStore.lastSeq` 在改用集合去重后成为死代码，已删除。

**下一步**：cutover（`AgentLoop` 切主路径 + ChatAgent 退场 + `check-retired.sh` 断言），
但按计划它依赖 shadow 数据；因此先做不依赖 shadow 的部分 —— **事件流推到 HTTP/SSE**（让前端能看实时进度）。

---

## Phase 2：`Session` 事件流 + 三态（2026-11-05）

**先补定义**：审计版计划里只写了"三态"没写哪三态（早期 master-plan 有，审计时丢了）。
现在写回计划并落成代码：**`exists` / `visible` / `live`**，三个**正交布尔**。

| 态 | 回答 | 存哪 | 谁改 |
|---|---|---|---|
| `exists` | 存储里读得到吗 | 事件文件存在性 | 创建/删除 |
| `visible` | 列表里该看见吗 | `meta.json` | 用户（归档 = `false`，**不删除**） |
| `live` | 现在有实体占着吗 | **内存 + 心跳** | 运行时 |

**8 种组合全真实存在**（有测试钉住其中两种最反直觉的）：
- `exists✓ visible✗ live✓` —— 后台体检在跑，但用户不想在列表里看到
- `exists✗ — live✓` —— 记录已删但运行没停（**必须先停再删**）

**`live` 不落盘**：它是"现在有没有实体占着"，落盘只会在崩溃后说谎。所以由内存注册表 +
心跳决定，带**惰性清理**（不靠后台任务），重启后自然全 false。

**事件流的存储格式就是协议格式**：一行一个 `EventProtocol.Envelope`。
"发给客户端的"和"存下来的"是同一形状 —— 不需要第二套序列化，回放与推送共用一套代码。

**按 seq 幂等**：重复/乱序 seq 直接忽略。这是"重放式挂起-恢复"成立的前提
（重试时不会把同一事件写两遍）。

**turn 级状态与 session 级三态是两层**（不合并）：`idle / running / awaiting_user`。
它**落盘**（作为 `turn_state` 事件）—— 否则挂起状态跨不过进程重启，
用户在下一轮回答时接不上。有测试证明"一个 `live` 会话里 turn 可以是 `awaiting_user`"。

**又踩了一次同一个坑**：`JsonUtils.parseObject` 返回 `JsonObject`，`get("data")` 拿到的也是
`JsonObject`（不是 `java.util.Map`）。用 `instanceof Map` 判断会**静默得空 Map** ——
现象是"事件存下来了但 data 全丢"，排查会一路跑到协议层。改用 `getObject().toMap()`。
这个坑我之前在 `parseArgs` 踩过一次，说明"确认库的返回类型"要成为反射动作。

**验证**：`SessionStoreTest` 16 例（exists 跟随存储 / **归档不删除** / **live 重启归 false** /
心跳过期 / markDead / **两种反直觉三态组合** / 事件往返有序 / **重复 seq 忽略且保留先写入的** /
断线重连 tail / 坏行跳过 / **turn 态跨进程存活** / 默认 IDLE / **live 与 awaiting 并存** /
账户隔离 / meta 计数）。全 reactor `mvn -o test` BUILD SUCCESS；
`data 243 / runtime 31 / quant 166 / script 18 / analyst 53 / app 143 = 654 passed`，0 failure，skip 2。

**下一步**：把 `AgentLoop` 接上 `Session`（事件旁路写入 + 心跳），然后 cutover。

---

## Phase 2：GraalJS 脚本宿主 —— 「改」落在搭接上（2026-11-05）

**GraalJS 25.0.5 本地仓库就有**（与 JDK 25.0.5 同版本），所以这一层是真做的，不是接缝。

**新模块 `jujin-agent-script`**：GraalJS + polyglot 体积大（数十 MB），不该压进 `runtime`
（那个模块只有契约与循环，依赖越少越好测）。只有 `app` 引它。

**`ScriptHost` 的沙箱：默认全关，白名单只开五件事**

| 函数 | 作用 |
|---|---|
| `call(name, args)` | 调用**已注册**的 harness（名字不在注册表内即失败） |
| `has(name)` / `list()` | 自省，避免模型瞎猜工具名 |
| `log(msg)` | 调试输出（收进结果，不落 stdout；**上限 200 条**） |
| `now()` | 冻结时钟（回放时同一脚本必须给同样结果） |

全关项：`allowHostClassLookup(name → false)` · `IOAccess.NONE` · `allowCreateThread(false)` ·
`allowNativeAccess(false)` · `allowCreateProcess(false)` · `EnvironmentAccess.NONE` ·
`PolyglotAccess.NONE`。

**`HostAccess.EXPLICIT` 而不是 NONE —— 这是被测试逼出来的**：用 `NONE` 连
`@HostAccess.Export` 的白名单函数也一起挡掉了（`Unknown identifier: call`）。
`EXPLICIT` 的语义正好是"只放行标了 @Export 的成员"，与"只开白名单"完全对应。

**`call` 进出都是 JSON 字符串**（不是 Map）：脚本侧只看到"字符串 → 字符串"，
没有对象图可以顺藤摸瓜。

**超时机制**：脚本跑在独立线程，到点 `context.close(true)` 打断（Graal 的取消语义）。
每次运行一个全新上下文、跑完即弃 —— 上一次的全局状态不会泄漏到下一次。

**`run_script`（app/talents）**：脚本能力的快照在**调用时刻**取（`run_script` 自己不在其中，防递归）。
它给模型的价值是**成本与可靠性**：多步流程写成脚本只需一次 LLM 往返，
而且脚本不会漏步、不会记错中间值。

**验证**：`ScriptHostTest` 18 例 —— 其中**逃逸测试是这一层的全部价值**：
`Java.type('java.lang.Runtime')` / `new java.io.File('/etc/passwd')` /
`Java.type('...').getRuntime().exec('id')` / `Polyglot.eval('python',…)` /
`read()` / `load()` / `process.env` / `new Thread()` **全部失败**；
**返回值里没有 `getClass`**（否则能顺着摸回宿主）；死循环被中止（600ms 超时，实测 <5s）；
日志有界；返回值只允许值类型。
`ScriptTalentTest` 10 例：多工具组合一次往返 / 自省 / **条件分叉用中间值** /
**工具失败可降级** / **`run_script` 不出现在脚本能力里** / 沙箱在工具层同样封死 /
超时在工具层生效 / 空脚本 / **无返回值时提示"最后一行要是表达式"**。

全 reactor `mvn -o test` BUILD SUCCESS；`data 227 / runtime 31 / quant 166 / script 18 / analyst 53 / app 143 = 638 passed`，0 failure，skip 2。

---

## Phase 2：`holding_review` —— 组合视角的一致性判定（2026-11-05）

**单票诊断只会说"这票该卖"，它不知道你压了 35% 仓位在上面。** 这就是体检要补的洞。

**`HoldingReview`（quant/risk，纯函数）**：把**权重**与**诊断结论**交叉比对，输出三级发现
（`HIGH` 必须处理 / `MEDIUM` 需要判断 / `INFO` 只是提示）：

| 规则 | 严重度 | 为什么它单看一只票看不见 |
|---|---|---|
| 重仓（≥20%）+ 看空 | **HIGH** | 问题不是"要不要卖"，是"**为什么还拿着**" |
| 重仓 + 置信度 < 60 | MEDIUM | 仓位重但依据弱 —— **信心不足的仓位最容易被情绪左右** |
| 轻仓（≤5%）+ 看多且置信 ≥70 | INFO | 可能是「看好却没下手」，也可能是主动试探仓 |
| 建议仓位与实际差 ≥15 个百分点 | MEDIUM | **你的配置与自己的结论不一致** —— 这是体检最独有的一条 |
| 全是 HOLD（≥3 只） | INFO | 一堆「都可以」的持仓，通常是**凑出来的**，不是选出来的 |
| 现金 ≥50% 且无看多 | MEDIUM | **空仓本身是立场，但它需要一个理由** |

**两条克制的选择**：
- 轻仓看多只报 `INFO`，**不升级成警报** —— 试探仓是正常策略，"看好"不等于"该重仓"
- 2 只全是 HOLD **不触发**"缺乏主张" —— 样本太小，那个判断不公平

**每条发现都必须带"可以做什么"**（`todo`），只有问题没有动作的建议等于没建议（有测试钉住）。

**`PortfolioTalents.holding_review`**：逐票 light 诊断（每只 12 次调用，最多 5 只按权重取前几）
→ 交叉比对 → 按严重度排序输出。说明里**写明成本与上限并给出零成本替代**（`portfolio_risk`），
否则模型会随手调一个 60 次 LLM 调用的工具。

**诊断失败的持仓不参与比对**（明确标注"该只未参与"）—— 缺数据不等于没问题。

**验证**：`HoldingReviewTest` 15 例（重仓看空 HIGH / UNDERWEIGHT 也算看空 / **重仓低置信是 MEDIUM 不是 HIGH** /
**轻仓看多只 INFO** / 建议差距方向正确 / 小差距静默 / 全 HOLD / **2 只不触发** / 高现金两例 /
空持仓 / 摘要三级 / 排序 / **每条都有动作**）+ `PortfolioTalentsTest` 4 例（两工具注册 /
**说明写明成本与替代** / 上限一致性）。全 reactor `mvn -o test` BUILD SUCCESS；
`data 227 / runtime 31 / quant 166 / analyst 53 / app 133 = 610 passed`，0 failure，skip 2。

**下一步**：TUI（6 周长跑项，可与其他项并行）或 GraalJS 运行时（脚本搭接）。

---

## Phase 2：DAG 工具化 —— `deep_diagnosis`（2026-11-05）

**这是 Phase 2 最重的一块**：在此之前 agent 只会查行情/搜新闻，回答不了"这票值不值得买"。

**`DiagnosisPort`（analyst）** —— 把 39 节点 DAG 挡在接口后面。

为什么需要端口：`AnalyseGraph` 是**具体类**，直接依赖它工具就无法离线测试（起真图要容器+数据+LLM）。
测试第一次跑就撞上了这一点（`Proxy` 报 "AnalyseGraph is not an interface"）——
所以按 `AgentModel` 同一条理由抽出端口，工具改为只依赖 `DiagnosisPort`。

**两方法而非一个带 depth 的方法**：档位是**两种能力**，不是同一调用的参数。分开后
调用方不会"不小心"把 light 传成 full。

**`deep_diagnosis`（app/talents）** 的三条边界：

| 边界 | 做法 | 理由 |
|---|---|---|
| **默认 light** | 不给 depth 走 21 节点/12 次调用 | 让"贵"（full：39 节点/27 次调用/2–5 分钟）成为**显式选择** |
| **一次最多 5 只** | 超限**显式拒绝**并给替代路径（`batch_score` / `portfolio_risk`） | 与 web 层 `AnalysisLimits.MAX_DIAGNOSIS_CODES` 同口径；静默截断会让模型以为诊断了全部 |
| **失败不扮成功** | 透出原因 + **分档给重试建议**（full 挂了建议先 light；light 挂了建议查数据，不搞死循环式建议） | 空结论会被当成"没有风险" |

**返回 null 也被显式标注** —— "诊断未返回结果…**不算作「没有风险」**"。

**验证**：`DiagnosisTalentsTest` 12 例（**默认 light 只调 light** / full 显式 / **超限拒绝且零调用** /
恰好 5 只允许 / 分隔符与去重 / **空白被注册表拒 vs 只有分隔符由工具兜** / 结果含决策·置信度·仓位·
理由·风险·退出计划·耗时 / **失败透原因且分档建议** / null 结果标注 / schema 声明 depth 枚举与成本）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 227 / runtime 31 / quant 151 / analyst 53 / app 129 = 591 passed`，0 failure，skip 2。

**下一步**：`holding_review`（组合体检：逐票 light 诊断 + 权重 × 决策的一致性检查）。

---

## Phase 2 起步：`portfolio_risk` —— 第一个组合视角 harness（2026-11-05）

Phase 1 的工具都在回答"这只票怎么样"。`portfolio_risk` 第一次回答**"我的钱整体什么风险"**。

**选它先做**：纯计算无 LLM、无依赖，还能立刻验证账户分区对不对。

**`PortfolioRiskService`（quant/risk，纯函数无 IO）** —— 四条口径在这里定死，避免各处重算不一致：

| 指标 | 口径 | 为什么 |
|---|---|---|
| 权重 | 持仓市值 / (**持仓 + 现金**) | 用总资产做分母 —— 否则半仓时权重全都虚高一倍 |
| 集中度 | top1 / top3 / **HHI(Σw²)** | HHI 对"两只各 30%"与"六只各 10%"敏感，只看 top1 看不出来 |
| 相关性 | 日收益 Pearson，样本 ≥ 20 | 样本太少不可信 —— **宁可不给，也不给看起来精确的噪声** |
| 回撤 | 按当前权重固定的历史净值最大回撤 | 不做动态再平衡（简化已在注释注明） |

**三处"不给假数"的选择**：
- `pearson` 样本不足或方差为 0 → **null**（不是 0，不是 NaN）
- 行业未知 → 归"未分类"而**不丢弃**（丢弃会让占比整体偏小）
- 权重相同的排序按代码升序（避免 diff 噪声）

**`PortfolioTalents`（app）**：把组合算成工具。**组合市值必须用现价，不能用成本价** ——
`PortfolioService.state()` 的持仓估值走成本价（历史原因），用它算权重得到的是"买入时的权重"，
一只翻倍的票权重早已翻倍而成本口径看不出来。取不到行情的持仓用成本价兜底，
并**在输出里点名哪几只是估算**。

**被测试纠正的一处口径**：`holdings/total > 0.8` 漏掉了"恰好八成仓"这个典型重仓组合。
改为 `>= 0.8` 并在注释里写明"八成仓及以上"。

**验证**：`PortfolioRiskServiceTest` 16 例（**分母含现金** / HHI 区分集中度 / 排序稳定性 /
**行业未知不丢弃** / 单票·行业·持仓数告警 / 空组合 / **样本不足返回 null** / 完全正相关 /
**常数序列返回 null** / 高相关告警 / 回撤三例 / topCodes）。全 reactor `mvn -o test` BUILD SUCCESS；
`data 227 / runtime 31 / quant 151 / analyst 53 / app 117 = 579 passed`，0 failure，skip 2。

---

## Phase 1 收尾：流式解析 + 事件协议 v1（2026-11-05）

**`LlmStreamParser`（analyst）** —— 把 SSE 的"帧"拼回"语义"。纯逻辑无 IO，所以流式路径的
核心正确性可以离线验证（真接上游时剩下的只是"读 socket → 喂行"）。

三条协议事实（实测会遇到的真形态）：
- **正文是字符串增量**，必须拼接；**tool_calls 是分片**，按 `index` 归并由 `ToolCallAccumulator` 处理
- **`id`/`name` 只在首帧出现**，`arguments` 逐帧拼接
- 容错：空行与 `:` 开头的 keep-alive 注释**忽略**（不计坏帧）、`data: [DONE]` 结束、
  非 `data:` 前缀忽略、**单帧 JSON 坏掉只跳过该帧**（不拖垮整条流，`badFrames()` 可观测）

**`EventProtocol` v1（runtime）** —— 给 TUI / Web 的**唯一信封**（两者 Phase 2/6 同时消费）。

| 字段 | 为什么需要 |
|---|---|
| `v` | 协议一定会扩容（加事件类型/字段）。没版本号时旧客户端遇到新事件要么崩要么静默忽略，两种都难查 |
| `seq` | SSE 断线重连要能判断"我漏了没有"；**并行工具会从多线程发事件**，用 `AtomicLong` 保证唯一 |
| `type` | 稳定字符串（改名字等于改协议），与内部类解耦 |
| `data` | 放 `Map` 而非内部对象 —— **重构 `AgentEvent` 不该改线上格式** |

时钟可注入（测试用固定时钟断言 `at`）。

**验证**：`LlmStreamParserTest` 8 例（正文增量拼接 / **tool_calls 分片归并** / 正文与调用并存 /
`finish_reason` 结束 / **keep-alive 与空行不计坏帧** / **坏帧跳过后续继续** / 空流给空文本 /
**并行调用交错按 index 归并**）+ `EventProtocolTest` 6 例（版本·序号·时钟 / **五种类型名稳定** /
finished 带计数 / 成功时无 error 字段 / `toMap` 键序稳定 / **并发下 seq 唯一**）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 227 / runtime 31 / quant 135 / analyst 53 / app 117 = 563 passed`，0 failure，skip 2。

---

## ✅ Phase 0 + Phase 1 完成

| Phase | 内容 | 状态 |
|---|---|---|
| 0 地基 | SQLite 换库 · 写闸 · 迁移工具 · 账户分区 · runtime 契约层 · talents 化 · 批量上限 | ✅ |
| 1 中枢 | `AgentLoop` · `LlmClient`→`AgentModel` 适配 · 流式分片累积 · 归因两表 · 9 个工具（6 轻 + web_fetch/doc_search/web_search + 投喂箱/read_document + 报告）× · shadow 接线 · 事件协议 v1 | ✅ |

测试从 Phase 0 起点的 **388** 涨到 **563**。

**Phase 1 尚未接线的两处（如实记录）**：
1. **流式 HTTP 传输**未接 —— 解析器与协议已就绪，但 `LlmClient` 尚无 `chatTurnStream`；
   等 TUI 需要实时显示时再接（那时才有消费者，现在接是空转）
2. **`web_search` 无 provider** —— 显式降级并给替代路径（`search_news` / `web_fetch`）

**下一步进 Phase 2**：TUI（6 周）· `Session` 事件流 + 三态 · DAG 工具化 + recipe ·
**GraalJS 运行时**（脚本搭接）· `portfolio_risk` / `holding_review`（组合视角）。

---

## Phase 1：`write_report` / `save_report`（2026-11-05）

**生成与存档拆成两个工具，中间夹着一次用户决定。** 合成一个带 `persist` 参数的工具有隐患 ——
模型可能"顺手"传 `true`；拆开后落盘必须是一次独立的、有明确意图的调用。

| 工具 | 行为 |
|---|---|
| `write_report(title, markdown, sources[])` | **只生成、不落盘** —— 草稿进内存（按内容哈希作 `reportId`），返回正文 + `reportId` + 提示"请询问用户是否存档" |
| `save_report(reportId, index=false)` | 落 `outputs/reports/agent-<date>-<slug>.md` + `.html`；`index=true` 时登记进本地检索 |

**`ReportStore` 的三个决定**：

- **草稿只在内存**（LRU 上限 20）：会话结束仍未存档的报告**自然丢弃** —— 这正是"不落盘"该有的样子，
  不留残余文件、不需要清理任务。
- **为什么需要草稿**：用户可能在几轮之后才说"存一下"。若存档要求模型把几万字重放进参数，
  这条设计在工程上就不成立（token 与出错率都不可接受）。**一个 id 就够。**
- **引用校验**：报告声明的 `sources[]` 对照 `DocumentStore` 的锚点检查；找不到的**告警不阻断**
  （报告仍有价值），但会把失效 id 回给模型 —— 让"结论哪来的"可纠正。

**`MarkdownHtml`**：极简渲染（标题/粗体/行内码/列表/引用/链接/分隔线），**刻意不实现表格与嵌套列表**
（投资报告以段落+列表为主，为罕见语法引入完整解析器不划算）。不复用 `ReportGenerator` ——
它只吃 `DiagnosisResult`，硬改会牵动 DAG 链路。

**引用锚点与落盘解耦**：`sources[]` 始终随报告返回（当轮可见）。**落盘可选，引用不可选** ——
否则"不落盘"会连"这条结论哪来的"一起丢掉。

**验证**：`ReportTalentsTest` 7 例（**生成阶段磁盘零变化** / 存档写出 md+html 且 YAML 头与列表渲染正确 /
**index=true 后能被 doc_search 搜到** / 未知 reportId 显式报错并提示重生成 /
**引用失效仍存档但告警** / 草稿有界 / schema 完整）。全 reactor `mvn -o test` BUILD SUCCESS；
`data 227 / runtime 25 / quant 135 / analyst 45 / app 117 = 549 passed`，0 failure，skip 2。

**下一步**：流式 + 事件协议 v1（Phase 1 最后一块），之后进 Phase 2（TUI / DAG 工具化 / GraalJS）。

---

## 更正：PDF 能力不是"延后"，是"已到期"+ 接缝落地（2026-11-05）

**我上一轮的说法有两处不准，先更正。**

### 更正 1（二次更正）：cindy 的 pdfjs **可以搬** —— 我说"搬不进来"是错的

第一次更正时我写了"实现是 pdfjs，代码搬不进 Java，只能借设计"。**这条是错的** ——
我们已经定了 **GraalJS**（ADR-001），js 库当然能跑。

而且读了 cindy 的实际调用才发现：**它已经把搬迁的工作做完了**。
`reviewPdfUtilityProcess.ts` 的 `getDocument` 配置刻意关掉了全部浏览器/Node 依赖：

```js
pdfjs.getDocument({
  data,                            // Uint8Array
  useWorkerFetch: false,           // 不 fetch
  useWasm: false,                  // 不 WASM
  maxImageSize: 1,
  isOffscreenCanvasSupported: false,   // 不 canvas
  isImageDecoderSupported: false,      // 不解码图片
  disableFontFace: true,               // 不渲染字体
  enableXfa: false,
  disableRange: true, disableStream: true, disableAutoFetch: true,
  verbosity: 0,
})
```

也就是说**它只做文本抽取**：输入 `Uint8Array` → `getPage(n).getTextContent()` → 拼文本。
这正是沙箱里能跑的形态。在 GraalJS 里需要补的只有：`Promise`（自带）、
`setTimeout`、`structuredClone` —— 后两者在我们"默认关闭"的集合里，**要显式放行**。

**两条路线都可行，接口同时容纳**：

| 路线 | 来源 | 要求 | 权衡 |
|---|---|---|---|
| **PDFBox**（Java） | solon-ai `PdfTalent` | pom 加 `pdfbox`（约 6MB） | JIT 执行快；纯 Java 无 shim |
| **pdfjs**（JS on GraalJS） | cindy 已验证配置 | **GraalJS 就位** + `pdfjs-dist`（约 1.6MB）+ 2 个 shim | 复用 cindy 成果；stock JDK 解释执行，大 PDF 慢 |

**两条当前都卡在同一件事**：离线取不到依赖（pdfbox jar / pdfjs 包）。而 pdfjs 还额外卡在
**GraalJS 排在 Phase 2** —— 所以它不能解决"Phase 1 想读研报"这个当下需求。

### 更正 2：盘点里"PDF 延后"的判断已失效

原理由是"HTML 报告已能覆盖阅读"。但"给 agent 一份研报让它分析"这条核心需求里，
**研报与年报就是 PDF** —— 所以 PDF 不是延后，是**需求已到期**。
`jujin-agent-tool-inventory.md` 已同步更正（划掉原判断并写明新理由）。

### 当时的唯一阻塞：离线取不到 pdfbox

`~/.m2` 无 pdfbox/openhtmltopdf，全盘也无该 jar。所以这轮**只做接缝，不做假装**。
（**已解决，2026-11-12**：下载 PDFBox 2.0.37，新增 `PdfBoxTextExtractor` 并换绑；见本节末尾。）

**`PdfTextExtractor`（data/web）**：

| 方法 | 作用 |
|---|---|
| `available()` | 实现是否可用（false 时上层显式降级） |
| `extract(byte[])` | 抽正文 |
| `unavailableReason()` | 给模型看的一句话（含替代路径） |
| `UNAVAILABLE` | 占位实现 —— **抽不到时抛，绝不返回空正文** |

三条安全约束写进接口注释（借自 cindy 设计）：**限页数 200 · 有超时 · 不在关键路径线程跑**
—— PDF 属于不可信输入（模型生成/用户投喂都可能畸形）。

**接缝的价值正在于此**：联网后**走哪条都行** —— 加依赖 + 新增一个实现类（PDFBox 约 30 行 /
pdfjs 约 60 行含 shim）+ 容器换绑一行。**其余代码一行不用改**（`PdfSeamTest` 用假实现证明了这点）。

**`DocumentExtractor` 的三条降级语义**（都不给空正文）：
- 抽取器不可用 → "PDF 抽取暂不可用（缺 PDFBox 依赖）… 请导出为 txt/md/html"
- 解析成功但无文字 → **"可能是扫描件/纯图片 PDF，需要 OCR"**（不是"文件里没内容"）
- 解析抛错 → 原始原因透出（如"加密 PDF"）

**验证**：`PdfSeamTest` 7 例（不可用时显式降级 / 不列入 supported / **假实现走通完整抽取** /
**空文字说明 OCR 缺失** / 抛错透出原因 / PDF 路径同样截断 / 非 PDF 不受影响）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 227 / runtime 25 / quant 135 / analyst 45 / app 110 = 542 passed`，0 failure，skip 2。

**已落地（2026-11-12）**：`org.apache.pdfbox:pdfbox:2.0.37` + `PdfBoxTextExtractor`
+ `CapabilityWiring` 换绑；32MB / 200 页 / 30s，只抽嵌入文字，扫描件仍报 OCR 缺失。

---

## Phase 1：投喂箱 + `read_document` / `list_inbox`（2026-11-05）

"给 agent 一份研报让它分析"落地，但**不开放任意路径**。

**为什么是投喂箱而不是任意读**：任意路径 = 沙箱失效（`../../etc/passwd`、`~/.ssh/id_rsa`）。
而"用户投喂 → agent 按名字读"两步就能满足真实需求，且可穷举（`list_inbox`）。
目录按账户隔离：`store/accounts/<id>/inbox/`。

**读进来之后走同一条物化通道**（`DocumentStore`）：一次解析多次使用，同时被 `doc_search` 索引
—— **投喂变成资产积累**，而不是一次性投喂。

**格式支持与显式降级（如实记录）**：

| 格式 | 状态 |
|---|---|
| txt / md / csv / json | ✅ 纯文本，带 charset 兜底 |
| html / htm | ✅ jsoup 抽标题与正文 |
| **pdf** | ✅（PDFBox 2.0.37）—— 只抽嵌入文字；扫描件无文字显式提示需要 OCR，不返回空正文 |
| office（docx/xlsx/ppt） | ❌ 显式降级 —— 需 POI（约 10MB） |

**为什么不支持时必须说出来**：投喂 PDF 却得到空正文，模型会断言"这份文件里没有相关内容" ——
**比报错危险得多**，因为它看起来像结论。

**被测试抓到的两个真 bug**：
1. `sanitize("../secret")` **没被拒** —— 我先剥路径再查 `..`，`../secret` 变成 `secret` 就通过了。
   这不会越权，但会**读到错的文件**（用户本指父目录）。改为先拒 `..` 再剥路径。
2. **纯文本 GBK 解成乱码** —— 无 Content-Type、无 meta 时 charset 探测只能回落 UTF-8。
   加兜底：UTF-8 解出替换字符（U+FFFD）时用 GBK 重解，取"坏字符更少"的那个；
   两者都烂则保留 UTF-8 并**明确标注可能乱码**（让模型知道这段文字不可靠）。

**验证**：`InboxAndExtractorTest` 15 例（名字消毒四种形态 / **拒上跳·控制字符·超长** / 按账户隔离 /
拒超大与空文件 / **二进制逐字节保真** / 纯文本 UTF-8 / **GBK 解码** / html 标题与正文 /
**PDF 显式降级** / office 降级 / 未知扩展名 / **截断显式** / isSupported 一致）
+ `DocumentTalentsTest` 6 例（空箱子话术 / 列举并标出不可抽取格式 / **读到正文并物化后可被 doc_search 检索** /
**PDF 明说不支持且不给空正文** / 缺文件提示 list_inbox / **拒路径穿越**）。
全 reactor `mvn -o test` BUILD SUCCESS；`data 220 / runtime 25 / quant 135 / analyst 45 / app 110 = 535 passed`，0 failure，skip 2。

**下一步**：`write_report` / `save_report`（生成与存档拆开，中间由 agent 征询用户）。

---

## Phase 1：`web_fetch` / `doc_search` / `web_search` 三个工具（2026-11-05）

底层（SSRF 闸 / 抓取 / 物化通道）上一轮已就绪，这一轮把工具壳装上。

**三个工具都是 `CostTier.FREE`（零 LLM）** —— 它们在**分层收敛里属于侦察层**：
agent 应先用它们把范围缩小，再决定要不要花 HEAVY 档跑诊断。

| 工具 | 行为 |
|---|---|
| `web_fetch` | 抓取 → 抽正文 → **顺手物化**（抓一次留一份，报告可复核、下次可检索）；SSRF 拒绝时**把原因回给模型**（它可换 URL） |
| `doc_search` | 搜**本地已积累**的语料（抓过的网页 / 投喂文档 / 报告），命中带日期 |
| `web_search` | **provider 未接入 → 显式降级**并给出替代路径（`search_news` / `web_fetch`） |

**核心纪律：失败要说清是哪种失败。** 「被安全闸拒绝」「抓取超时/网络错」「语料里没命中」
「索引读不出来」是四件事，回给模型的话必须不同 —— 混成一句，模型会把"抓不到"当成"这事没发生"。

**`doc_search` 的实现取舍（如实记录）**：Lucene 需要三个 jar，当前环境离线取不到；
而 jujin 语料是"千级文档"，线性扫描够用。所以 v1 是**零依赖扫描 + 二段计分**：

```
score = 整串命中次数 × 3 + 双字（bigram）命中次数
```

中文无空格分词，双字切分是小语料下最稳的近似且不需词典。**换 Lucene 是替换实现而非改调用方** ——
所以接口按"能换"设计，测试只断言行为不断言实现。

**三条检索纪律**：命中**必带日期**（复盘只能看当时已有的）· **只搜已落盘**（不搜实时抓取，
否则同一查询不同时间给不同答案）· **空结果与失败分开报**。

**验证**：`DocSearchStoreTest` 9 例（整串命中并按分排序 / **双字覆盖散落词** / 空语料与失败区分 /
未命中报检索篇数 / 按来源类型过滤 / **日期窗口** / 空查询 / limit / **命中带 publishedAt+fetchedAt**）
+ `WebTalentsTest` 6 例（三工具声明 / **内网·云元数据·file:// 全部被拒且带原因** /
`web_search` 显式降级给替代 / 空语料话术 / 命中带日期 / schema 完整）。全 reactor
`mvn -o test` BUILD SUCCESS；`data 205 / runtime 25 / quant 135 / analyst 45 / app 104 = 514 passed`，
0 failure，skip 2。

**下一步**：`read_document` + 投喂箱（复用同一物化通道），然后 `write_report`/`save_report`。

---

## Phase 1：`web_fetch` 底层 —— SSRF 闸 + 抓取 + 物化通道（2026-11-05）

路径追踪里的**断点 A**（抓来的东西只活一次）开始补。这一轮先把地基三件建好，工具壳下一轮。

**`SsrfGuard`（data/web，纯函数）**：抓取能力 = "从本机发任意请求"的原语，这道闸就是它的能力边界。

检查顺序（先便宜后昂贵）：协议 → URL 内嵌凭据 → 主机名黑名单（`localhost`/`*.local`/`*.internal`）
→ 字面量 IP 段（环回/私有/链路本地/CGNAT/组播/保留）→ **主机名解析后的任一地址**（挡 `evil.com → 127.0.0.1`）。

**已知残余风险如实写在类注释里**：DNS rebinding 挡不住（校验时解析到公网、连接时解析到内网）；
彻底解决需要"解析一次按 IP 连"，而 `HttpClient` 不提供。本闸把攻击面从"任意内网"降到"需要 rebinding 时序"。

**`WebFetcher`（data/web）**：**没有复用 `HttpGateway`** —— 它把响应体按 UTF-8 解码成 String，
而 A 股信息源大量是 GBK/GB2312，用 UTF-8 解会得到**一串乱码且不报错**（最坏的失败形态：
模型认真分析乱码）。本类直接读 `byte[]` 再按 `Content-Type` 的 charset 解码，缺失时看 HTML meta，
最后回落 UTF-8。四道硬闸：SSRF 准入 · 30s 超时（上限 120s）· 5MB 响应体 · 输出 200K 字符且**显式标记截断**。

**`DocumentStore`（data/web）**：物化通道 —— 网页与投喂文件走同一条路。

```
正文 → outputs/extract/<sha256>.txt
     → index.jsonl 记 SourceRef{ id, kind, uri, title, sha256, chars, truncated, publishedAt, fetchedAt }
```

- 落在 **Layer 4（可重建）** 而非 `store/`：正文随时可由源重建，放"不可丢"层只让备份变大
- **按内容哈希去重**：同页抓两次 → 同一文件；索引按 `id` 幂等，重抓不膨胀
- **`truncated` 必须落进锚点**：否则模型以为读全了
- 索引单行坏掉只跳过那一行（派生数据不值得为整表崩）

**被测试抓到的自身 bug**：`charsetFromMeta` 对 `<meta charset="gbk">` 返回 null ——
遇到开引号直接终止扫描得到空值。修法：先跳过开引号再按对应引号收尾。这正是"GBK 站点"这条路径的关键一环。

**验证**：`SsrfGuardTest` 10 例（放行公网 / 拒非 http / 拒内嵌凭据 / 拒环回 / 拒私有段 / **拒云元数据 169.254.169.254** / 拒黑名单主机名 / 拒 CGNAT·保留段 / 拒畸形 / **不过度拦截 172.15 与 172.32**）+ `DocumentStoreTest` 10 例（物化哈希 / 同内容幂等 / 同文不同 URL 共享文件但各留 ref / 截断标记保留 / 索引跨实例 / 坏行跳过 / charset 四种形态 / meta 引号 / 未知 charset 回落 / **GBK 字节解出中文**）。全 reactor `mvn -o test` BUILD SUCCESS；`data 196 / runtime 25 / quant 135 / analyst 45 / app 98 = 499 passed`，0 failure，skip 2。

**新增依赖**：`org.jsoup:jsoup:1.19.1`（HTML→文本，`read_document` 的 html 分支共用）。

**下一步**：`WebFetchTalent`（工具壳）+ `web_search`，然后 `doc_search` 索引 `outputs/extract`。

---

## Phase 1：`AgentLoop` shadow 接线（2026-11-05）

两条路并行、只记录：线上请求照常走旧路（用户看到的永远来自旧路），**同一句输入**额外喂给
`AgentLoop`，结果落 `shadow_turn` 表。目的是回答一个具体问题：**agent 到底比规则路由强还是弱。**

**`ShadowRunner` 的五条安全边界**（每条对应一个真实事故形态）：

| # | 边界 | 默认 |
|---|---|---|
| 1 | **默认关闭** —— shadow 要花 LLM 钱，必须 `SHADOW_ENABLED=true` 才跑 | 关 |
| 2 | **日预算** `SHADOW_MAX_PER_DAY`（默认 30）—— 超了静默跳过，防一次批量操作打穿预算 | 30 |
| 3 | **单并发 + 有界队列（16）+ 满即丢** —— shadow 绝不和线上抢上游配额；**丢样本可接受，拖慢用户不行** | — |
| 4 | **绝不抛给调用方** —— 对照实验不得影响业务 | — |
| 5 | **失败也记录** —— agent 跑挂同样是数据（经常挂就说明还不该切主路径） | — |

**接线顺序很重要**：`ChatHandlers.SendMessage` 里**先 `sendJson` 回响应，再触发 shadow**
（fire-and-forget）。反过来会让用户等待对照实验。

**`shadow_turn` 表**（`AttributionStore`）：`at / account_id / market / user_message /
rule_text / agent_text / agent_stop / agent_turns / agent_tool_calls / agent_tool_fails /
elapsed_ms / error` —— 两路文本并列存，差异一眼可见；`shadowCount()` 直接服务截止条件（≥30 次）。

**被测试纠正的一处认知**：模型抛异常时是 **`AgentLoop` 自己收住**（返回 `MODEL_ERROR`），
不是冒到 `ShadowRunner`。这比外层 catch 更好 —— 循环知道它在第几轮挂的、已调几次工具，
这些都要进记录。`ShadowRunner` 的 catch 只兜"循环之外"的失败。

**验证**：`ShadowRunnerTest` 6 例（关闭时零成本且不动预算 / 日预算挡住第 3 次 / **模型失败被收住并记录** / 两路同输入并列记录 / 空白输入跳过 / 异步路径真落库）。全 reactor `mvn -o test` BUILD SUCCESS；`data 176 / runtime 25 / quant 135 / analyst 45 / app 98 = 479 passed`，0 failure，skip 2。

**当前状态与截止条件**：shadow 已可运行但默认关闭；`shadowCount() ≥ 30` 或线上跑满 2 周、
并产出"agent 与规则路由的差异清单"后即可收尾（否则它会变成第二个 ChatAgent）。

**下一步**：Phase 2 的 `ChatAgent` 退场（cutover）需先有 shadow 数据；在此之前先补 Phase 1 剩余
（`web_fetch` / `web_search` / `doc_search` / `read_document` + 投喂箱 / `write_report` / 流式事件协议）。

---

## Phase 1：6 个轻工具就绪（shadow 的前置）（2026-11-05）

`AgentLoop` 若手上没有工具，shadow 只能测"意图分类"，测不到"agent 编排"。所以先补工具。

**盘点发现的事实（改变了对这批工作的定性）**：`ChatAgent` 里
`handleGetQuote` / `handleSearchNews` / `handleSearchStock` / `handleManageWatchlist` /
`handleGeneralChat` **全是 TODO 桩**，返回"功能即将推出，敬请期待！"。
也就是说：能力早就实现了（行情/新闻/索引/自选服务都在），**但聊天路径从来没接上**。

所以这批工具**不是重构，是首次把已有能力交到对话手里**；也意味着在这些意图上
agent 会**严格优于**当前规则路径（后者现在只会说"敬请期待"）。

**`LightTalents`（app 模块，`CostTier.FREE`，零 LLM）**：按账户 + 市场构造**请求级**注册表，
工具闭包捕获当前账户（自选读写只作用于该账户的数据分区）：

| 工具 | 依赖 |
|---|---|
| `get_quote` | `TencentQuoteClient` |
| `search_news` | `NewsClient.search(query, market, from, to)` |
| `search_stock` | `StockInfoIndex.search` |
| `list_watchlist` / `add_to_watchlist` / `remove_from_watchlist` | `WatchlistStore`（账户分区） |

**两层空参数语义（测试钉住）**：空白值由注册表在进工具前拒（`缺少必填参数`）；非空白但切完为空（`,,,`）由工具自己回人话。前者更早更统一，后者兜住"用户输了一串分隔符"。

**验证**：`LightTalentsTest` 6 例（六个工具声明与顺序 / 每个都有说明与 object schema / 必填声明 / **自选增删只作用于当前账户** / 分隔符解析中英文逗号·顿号·空格 / 两层空参数）。全 reactor `mvn -o test` BUILD SUCCESS；`data 176 / runtime 25 / quant 135 / analyst 45 / app 92 = 473 passed`，0 failure，skip 2。

**已知覆盖缺口**：`get_quote` / `search_news` / `search_stock` 的**行为层**未测 —— 它们要真行情/真新闻（集成本性，与 AGENTS.md"实盘 API 无 mock"一致）。声明层已测，因为声明错了现象是"模型答得很傻"，排查会跑去改提示词。

**下一步**：`AgentLoop` shadow 接线（线上请求走旧路、同输入额外喂新路、只记录，含截止条件）。

---

## Phase 1：归因埋点两张表落地（2026-11-05）

计划里"两张表先建先写"完成。它们**与聊天层无关** —— ChatAgent 退场后照常工作。

**`AttributionStore`（`data` 模块，SQLite）**：

| 表 | 回答什么 | 谁写 |
|---|---|---|
| `node_attribution` | "这次诊断哪一步慢 / 哪一步失败" | DAG 节点拦截器 |
| `decision_ledger` | "我当时的判断，后来对不对" | 诊断落库时写一行；收益回填留 Phase 3 |

设计要点：
- **两张表分开**：诊断历史是 append-only 结论快照，账本要能被**原地回填**（T+N 真实走势）并长期累积统计 —— 两种写模式不该混一张表。
- **回填字段先留空是刻意的**：诊断当天不可能知道未来收益；Phase 1 把表结构与写入就位，Phase 3 只补回填任务，避免那时再改表（0.x 不承诺回滚）。
- **埋点失败吞掉**（debug 级）：观察手段不得让业务失败。

**`NodeAttributionInterceptor`（analyzer，第二个 `FlowInterceptor`）**：

为什么**不塞进 `DiagnosisInterceptor`** —— 后者在 `listener == null` 时直接早退（它服务 SSE 推送）。而归因与有没有人订阅无关：**批量诊断、回测回放、定时任务都不带 listener**，恰恰是这些最需要成本分析的长任务会没有数据。所以单开一个拦截器，用 `contribute(...).add(Class)` 让容器注入而不是 `new`。

**`decision_ledger` 写入点**：`DiagnosisStoreV2.save()` 的**幂等闸之后** —— `diagnosis_id = "市场:标的:风格:日期"`，同一天同风格重跑覆盖同一行。账本是用来算准确率的，重复行会直接把统计带偏。

**被测试抓到的自身错误**：`AttributionStore` 的查询写成 `list(row -> …)` —— freeway 的 `Query` 只有 `list(Class)`，编译就失败（这个坑前面踩过一次，说明"确认 API 形状"要成为习惯而不是偶发）。

**验证**：`AttributionStoreTest` 8 例（节点读写与同键覆盖 / 空 ticker 容错 / 长错误截断 512 / 账本幂等 / 回填日期窗口 / 表结构与版本键 / **写失败被吞** / 空数据）+ `NodeAttributionInterceptorTest` 7 例（错误为 null 即成功 / 失败保留原文 / **空 ticker·style 归一为 ''** / 市场缺省 CN / 负耗时归零 / 空日期回落今天 / 日期归一四种输入）。全 reactor `mvn -o test` BUILD SUCCESS；`data 176 / runtime 25 / quant 135 / analyst 45 / app 86 = 467 passed`，0 failure，skip 2。

**已知覆盖缺口（如实记录）**：`FlowContext.of()` 是框架包内可见，跨包造不出来，所以拦截器里"从 FlowContext 取 market/code/style/date"那 6 行胶水**没有单测**。可错的映射已抽成纯函数并有测试；胶水靠容器装配测试（`DiagnosisPipelineAssemblyTest`）间接保证。

**下一步**：`AgentLoop` shadow（线上请求走旧路、同输入额外喂新路、只记录，含截止条件）。

---

## Phase 1：`LlmClient` → `AgentModel` 适配 + 流式分片累积（2026-11-05）

循环搬到 agent 层后，客户端只该回答"**这一轮模型要什么**"，不再自己跑循环、自己执行工具。

**新增**：

| 类型 | 作用 |
|---|---|
| `LlmClient.chatTurn(messages, tools)` | **单轮**接口：返回原始 `JsonObject`（`tool_calls` 原文要原样回灌，二次序列化会丢并行调用的 index/id） |
| `LlmAgentModel` | 适配器：`AgentMessage` → OpenAI 兼容消息、`ToolSpec` → `tools[].function`、原始响应 → `AgentTurn` |
| `ToolCallAccumulator` | **流式** `tool_calls` 分片累积（纯逻辑、无 IO） |

**顺手补掉一处真缺口**：`AgentMessage` 原来不带 assistant 的 `tool_calls` —— 而 OpenAI 兼容协议要求
`assistant.tool_calls` 出现在 `tool` 结果之前，**只回灌结果会被上游判"tool message without preceding tool_calls"**。
客户端时代它自己维护 raw 消息所以没暴露；历史改由 `AgentLoop` 维护后必须显式表达。已改为
`AgentMessage.assistant(text, toolCalls)`，`AgentLoop` 每轮都带上。

**`ToolCallAccumulator` 按协议处理三条反直觉规则**：

1. **按 `index` 归并，不是按到达顺序** —— 并行调用时两路分片交错（0,1,0,1…），按顺序拼会把两个调用的参数搅在一起
2. **`id`/`name` 只在首片出现** —— 取"首个非空值"，不能每次覆盖
3. **`arguments` 是字符串增量** —— 必须拼完再解析，中途每片都不是合法 JSON

解析失败时**不丢调用**（args 空、name 保留 + `rawArguments()` 留原文），让上层把"参数坏了"作为工具错误回灌，而不是静默少一个调用（静默少调用会让模型以为没调）。

**过程中被测试抓到的两个自身错误**：
- `parseArgs` 只判 `instanceof Map` —— 而 freeway 的 `JsonUtils.parse` 返回 **`JsonObject`**（不是 `java.util.Map`），于是静默得空参数。现象会是"工具收到空参数"，排查会一路跑到工具实现里。
- 测试假客户端 `LlmClientFake` 需随接口新增方法补齐 —— 说明加接口方法确实会强制所有实现表态。

**验证**：`ToolCallAccumulatorTest` 8 例（单调用跨片 / **并行交错按 index 归并** / 无参调用 / 参数坏保留调用 / 无名丢弃 / 无 id 兜底 / 空片 / 按 index 排序）+ `LlmAgentModelTest` 9 例（system 注入一次 / 空 system 省略 / **assistant 带 tool_calls 且 tool 带 call_id** / 声明翻译 / 有调用返 calls / 无调用返 text / 无名跳过 / 参数坏保留 / 客户端异常透传）。全 reactor `mvn -o test` BUILD SUCCESS；`data 168 / runtime 25 / quant 135 / analyst 38 / app 86 = 452 passed`，0 failure，skip 2。

**同时修正一条计划判断**：`LlmClientDefault` 里**已有全局 LLM 并发信号量**（`GLOBAL_CONCURRENCY`，默认 8，可 `LLM_MAX_CONCURRENCY` 调整）—— 计划里"缺并发闸"的说法不准确，闸在，只是此前没被识别。

**下一步**：`AgentLoop` shadow（两条路都跑、只记录对照）+ 归因埋点两张表。

---

## Phase 1 起步：`AgentLoop` —— 控制流从代码搬进模型（2026-11-05）

`jujin-agent` 此前虽名 agent，形态是"精心设计的流水线 + 会说话的壳"：`switch(intent)` 决定做什么、39 节点 DAG 决定怎么做，**编排全在代码里**。这一轮开始把控制流搬进模型。

**新增（`jujin-agent-runtime`，全部可离线验证）**：

| 类型 | 作用 |
|---|---|
| `AgentModel` | **模型端口**：循环只依赖它，领域侧把 `LlmClient` 适配过来。正因为它是个接口，循环的正确性能在**无网络、无真模型**下测出来 |
| `AgentMessage` | 最小消息形态（USER / ASSISTANT / TOOL），tool 消息**必须带 `toolCallId`** —— 并行多工具能正确对齐的唯一凭据 |
| `AgentTurn` | 一次响应：工具调用列表 + 文本。调用 id 由模型给，回灌原样带回 |
| `AgentLoop` | 循环本体：四件事，一件不多做 |
| `AgentEvent` | 可观察事件（轮开始/模型响应/工具起止/结束），trace 与 TUI 各自订阅 |
| `StopReason` | `MODEL_DONE` / `MAX_TURNS` / `MODEL_ERROR` —— **终止必须显式** |

**三条刻意设计**：

1. **工具失败回灌、不上抛**：未知工具带回**可用名单**、缺参数指明缺哪个、工具自身异常保留原文 —— 全部以"工具结果"形式喂回模型，让它换策略。上抛会把一次可恢复的工具错误变成整轮对话失败。
2. **轮数上限是硬停止**：模型可能自问自答到天荒地老（默认 12 轮、单轮 ≤8 个工具调用）。触顶时返回 `error="达到轮数上限…任务未收尾"`，**不给看起来正常的空结果**。
3. **单轮超量不静默截断**：要求 10 个工具而上限 8 时，回灌 `REFUSED: …请拆成多轮`，让模型自己收敛。

**验证**：`AgentLoopTest` 11 例，全部离线（剧本模型 + 内存工具）：一轮收尾 / 链式回灌且 `toolCallId` 对齐 / 声明原样传给模型 / 未知工具带名单回灌 / 缺参数回灌 / 工具异常保留原文 / 触顶显式终止 / 超量 REFUSED / 模型异常显式终止 / 事件覆盖每一步 / 观察者抛错不影响主流程。全 reactor `mvn -o test` BUILD SUCCESS；`data 168 / runtime 17 / quant 135 / analyst 29 / app 86 = 435 passed`，0 failure，skip 2。

**下一步（Phase 1 继续）**：`LlmClient` → `AgentModel` 适配（含流式与 `tool_calls` 分片累积）、`AgentLoop` shadow（两条路都跑只记录）、归因埋点两张表。

---

## `jujin-agent-runtime` 模块 + 工具 talents 化（2026-11-05 · Phase 0 Day 8）

Phase 0 最后一块：把 agent 与 harness 之间的契约层独立出来，并把"工具"从
`static List + if/else` 的旧形态改成自描述注册表。

**新模块 `jujin-agent-runtime`**（只依赖 `freeway-commons` + slf4j，不碰领域与 HTTP）：

| 类型 | 作用 |
|---|---|
| `Talent` | 一个**自描述**工具：名字 / 说明 / JSON Schema / 执行体，绑在同一个对象上 |
| `ToolSpec` | 纯数据声明快照，供上层（`LlmClient.Tool`）适配而不依赖实现 |
| `TalentRegistry` | 唯一真相：`specs()` 与 `invoke()` 同源；重名即失败；未知名带可用名单；必填前置校验；工具失败保留原文 |
| `CostTier` | FREE / CHEAP / HEAVY —— 编排"分层收敛"（FREE 扫全量 → CHEAP 筛候选 → HEAVY 深挖）的可执行形式 |
| `ModelTier` + `ModelTierPolicy` | fast/deep/thinking 的**纯策略**（无 HTTP、无配置解析），可单测 |

**`ResearchManager` 完成迁移**（旧形态的三个静默失效点全部消除）：
- 旧：`private static final List<Tool> TOOLS`（schema 一处）+ `if ("searchNews".equals(name)) ... else if`（分发另一处）+ `return "Unknown tool: " + name`（第三处）——**改名只改一处就静默失效**。
- 新：`toolsFor(code, market, session)` 按请求上下文装配 3 个 talent，schema 与实现同源；executor 只做 `registry.invoke(...)`。
- 行为改进：未知名现在回 **"Unknown talent: X — available: searchNews, getFundFlow, deepenData"**，模型能立刻改正而不是重试同一个错名字（该类曾记录过"统一报 Unknown tool 导致反复重试"的坑）。

**模块依赖方向**：`data → runtime → quant/analyst → app`。runtime **不反向依赖领域模块**，否则它就不再是"契约层"，而会变成第二个 app。

**验证**：新增 `TalentRegistryTest` 6 例（声明与执行同源/重名拒绝/未知名列名单/缺参数前置拒绝/失败保留原文/空名拒绝）。全 reactor `mvn -o test` BUILD SUCCESS；`data 168 / runtime 6 / quant 135 / analyst 29 / app 86 = 424 passed`，0 failure，skip 2。

**Phase 0 到此完成**。剩余进入 Phase 1（中枢）：`AgentLoop` shadow、流式 + 事件协议、归因埋点两张表、流式重试语义。

---

## 批量诊断上限收到 5 只，且上限只留一个真相（2026-11-05）

**需求**：批量诊断一次最多 5 只（原为 10）。

**为什么不是做 LLM 并发闸**：多账户**不会同时使用**，任一时刻只有一个账户、一条任务链在跑。真正的成本风险不来自并发，而来自**一次请求装了太多只股票**（每只 full 档 27 次 LLM 调用、2–5 分钟）。所以在入口卡数量，比在 LLM 客户端加一层信号量更直接、更少侵入。

**改动**：
- 新增 `AnalysisLimits`（`web` 包）：`MAX_DIAGNOSIS_CODES = 5` + `requireDiagnosisBatch(count, what)`。
- 三个"每只股票跑一次完整诊断"的入口统一走它：
  | 入口 | 原上限 |
  |---|---|
  | `POST /api/batch/{market}`（自选股批量诊断） | 10 |
  | `GET /api/compare?codes=`（跨股对比） | 10 |
  | `GET /api/backtest/batch/{market}`（自选股批量回测） | **无上限** |
- 回测那条尤其值得记：`DiagnosisReplayService` 逐交易日调 `diagnoseWithDate`（每日约 30 次 LLM 调用），原先按整份自选循环无上限 —— 10 只 × 30 天 = **300 次 full 诊断**。

**为什么集中在 `AnalysisLimits`**：批量诊断与跨股对比历史上各自维护过上限（都是 10），两份常量必然漂移 —— 与 `LlmGate` 类注释记录的"两份 503 路径清单漂移"是同一类问题。

**超限行为**：**显式拒绝**（400 + 实际只数 + 上限 + 替代路径"改用批量评分"），不静默截断。截断会让调用方以为"全跑完了"，这与本项目反复出现的降级陷阱（静默 reseed、静默取默认 0、静默返回空）是同一种病。

**已核实不涉及 LLM 的逐股循环**（不加限制）：`Sentiment`（读已存诊断）、`WatchlistOverview`（读行情+已存历史）、`existsToday` 状态查询。

**验证**：新增 `AnalysisLimitsTest` 4 例（上限为 5 / 边界放行 / 超限拒绝且文案可行动 / 两入口共用同一限值）。全 reactor `mvn -o test` BUILD SUCCESS；`data 168 / quant 135 / analyst 29 / app 86 = 418 passed`，0 failure，skip 2。

---

## 账户下沉：账户是数据分区，不是身份（2026-11-04 · Phase 0 Day 7）

**目标**：同一人管多个组合（实盘/模拟/家人），**不是多用户**。无登录层，`local` 开箱即用。

**新增**：

- `AccountContext(accountId, accountName, operatorId, defaultMarket)` —— `operatorId` 本地恒为 `null`（不伪造身份），为将来云端身份层预留；上云只加身份层，不改数据模型。
- `AccountStore` —— `accounts.json`：账户列表 + **当前账户持久化**（切了重启还在）+ 首装自动 `local` + 文件损坏自愈回 `local`。
- `StoragePaths` 账户分区：`store/accounts/<id>/…`，并新增 **accountId 合法性闸**（字母/数字/下划线/连字符，1..64）。
- `WatchlistStore` / `PortfolioService` 改为按**当前账户**解析路径；`PortfolioService` 加 `ensureAccountBound()` —— 每次对外操作前比对账户，变了就重载内存态（否则切账户后仍看到上一个账户的持仓，最坏会把交易记到错账户）。
- `ChatHandlers` 三处 `"default"` 兜底删除，会话归属改为 `accounts.current().accountId()`。

**为什么 accountId 要做成路径片段的安全闸**：它直接拼进文件路径。若允许 `../`，等于开放任意路径读写。现在非法 id 在 `AccountContext` 构造、`AccountStore.create/switchTo`、`StoragePaths.accountDir` 三处都会被拒（测试覆盖 `../escape`、`a/b`、超长、非 ASCII、含空格）。

**旧布局一次性迁移**（幂等、不覆盖、老用户升级后数据还在）：
- `store/watchlist/<market>.json` → `store/accounts/local/watchlist/`
- `store/portfolio.json` → `store/accounts/local/portfolio.json`

**过程中修掉一个既有缺陷**：`WatchlistStore` 首访播种返回的是 `Set.of(...)`（**不可变**），而 `update()` 的回调直接在传入集合上 `add/clear` —— 于是"新账户第一次 update"必抛 `UnsupportedOperationException`。旧测试没暴露是因为它们都先 `load()` 一次（触发落盘、第二次读回可变 `LinkedHashSet`）。改为播种即返回可变副本。

**并发闸口径修正（同日）**：多账户**不会同时使用** —— 任一时刻只有一个账户在用。所以原计划里的"全局 + 每账户"双层 LLM 并发闸，**每账户那层是多余的**，改为**单一全局闸**；账户切换是串行的显式动作，不需要账户级配额。

**由此暴露并修掉的隐患**：`PortfolioService` 原来每次写盘都读 `accounts.current()` 拼路径。`execute()` 是"算 + 写"一体的临界区，**若中途切账户，交易会被记到另一个账户上**。改为**按 `loadedAccountId` 快照拼路径**：数据永远落回"它被计算时的那个账户"，切换只在下一次操作前生效。
顺带修掉 `reload()` 的顺序错误（原先先按旧账户建目录、再切账户读盘，等于给旧账户建了空目录）。

**验证**：新增 `AccountStoreTest` 9 例（首装/持久化/幂等 create/非法 id 拒绝/损坏自愈/**两账户自选物理隔离**/旧布局迁移/路径互异）+ `PortfolioServiceTest` 增 3 例（切账户换数据域/快照不变量/持仓文件物理隔离）。全 reactor `mvn -o test` BUILD SUCCESS；`data 168 / quant 135 / analyst 29 / app 82 = 414 passed`，0 failure，skip 2。

**测试自身的一次假阳性**也记下来：隔离测试最初用 `600519` 当探针，而它恰好在 CN 默认播种列表里 —— 新账户首访播种后"看到了 600519"，测试误判为串账户。改用不在默认列表里的 `999999` 才是有效探针。

---

## H2 → SQLite 迁移工具 + 抓出 3 个换库缺陷（2026-11-04 · Phase 0 Day 5-6）

换库最后一块：旧库 `*.mv.db` 的数据要搬进新库 `*.db`，否则用户升级后看到"数据全空"。

**`H2ToSqliteMigrator`**（`app/src/test/.../migration`，一次性工具）：
- 两个库（`store/fundamentals`、`store/market`）、6 张表；H2 以 **只读** 打开（`ACCESS_MODE_DATA=r`），绝不改旧库。
- 逐字节搬运（不走 store：`daily_chunk.payload` 是打包 BLOB，经 store 会重编码，既慢又可能改字节）。
- **四道校验**：行数 / 抽样摘要（首·中·尾各 20 行逐列比）/ 聚合（数值列 SUM·MIN·MAX）/ 列名映射逐字段。
- 默认**拒绝覆盖**已有目标数据（需 `-Dmigrate.overwrite=true`）；`-Dmigrate.dryRun=true` 只统计不写。
- 跨引擎值比较走 `canon()` 规范化（源侧 `BigDecimal 4.6E10` vs 目标侧 `Double 4.6E10` 直接比对象会假报不一致）。

**迁移工具本身被测试**（`H2ToSqliteMigratorTest` 4 例）：用**真实 store 造 H2 夹具**、搬迁、再用**真实 store 读回**；不手写 DDL、不手造字节。过程中抓出 3 个缺陷：

**缺陷 A（我 Day 3 引入的回归）** `FinDataStore.ensureColumn` 在 H2 上失效。
Day 3 用 `dialect().existingColumns()` 替代 `ADD COLUMN IF NOT EXISTS`，但 H2 在 MySQL 兼容模式下把标识符**大写**存进 `INFORMATION_SCHEMA`，方言实现按小写表名查 → 返回空集 → 误判"列不存在" → ALTER 撞 `Duplicate column name`，**夹具初始化即失败**。
当时没暴露是因为所有测试都已切到 SQLite，H2 路径无人走。改为：列清单只当快路径，幂等性由**容忍 duplicate column 错误**保证。

**缺陷 B（我的迁移器 bug）** upsert 冲突列传错：传了全部列，SQLite 直接报 `ON CONFLICT clause does not match any PRIMARY KEY or UNIQUE constraint`。改为规格里显式声明 `keyColumns`（真实 PK）。

**缺陷 C（生产缺陷，换库即中）** `CAST(x AS VARCHAR)` + `CLOB` 列类型组合，在 SQLite 上把值变成驱动内部的 CLOB 描述串（`clob1: '{"pb":8.1,"pe":13.4}'`），`deserializeFactorMap` 解析失败 → **因子读取静默返回空 Map**。
Day 3 我跳过了计划里的"CLOB → TEXT"，因为当时兼容性测试通过了；迁移测试暴露它其实会中。
改动：① 5 处 `CAST(… AS VARCHAR)` 全部去掉（两引擎都能直读文本列）；② DDL 里 3 处 `CLOB` → `TEXT`（`factors_json` / `indicators_json` / `sector_heat_json`）。

**验证**：全 reactor `mvn -o test` BUILD SUCCESS；`data 159 / quant 135 / analyst 29 / app 79 = 402 passed`，0 failure，skip 2。

**仍然遗留（Phase 0 后续）**：账户下沉（`AccountContext` 贯穿 + `store/accounts/<id>/`）、LLM 层并发闸、`jujin-agent-runtime` 模块与 talents 化。另外迁移工具目前是"手动跑一次"，尚未接入启动期自动检测（首次以 SQLite 启动且检测到旧 `*.mv.db` 时提示/自动迁移）。

---

## SQLite 写串行化：WriteGate（2026-11-04 · Phase 0 Day 4）

**问题**：SQLite 单写者模型，但连接池仍是 20 条连接。WAL 让读不被写阻塞，**只剩写需要排队**；此前完全依赖 `busy_timeout=5000` 退避，长批量（全市场因子 × 多日）持锁期间会把短写（版本键、单日快照）堵死。

**改动**：

- 新增 `WriteGate`（data/db）：进程级唯一的公平 `ReentrantLock` 写闸。
  - **为什么公平**：非公平锁下长批量持锁时，后到的短写可能被反复插队而饥饿。
  - **为什么静态单例**：SQLite 写锁是**文件级**的，与连接、store 实例无关；做成注入会出现多个互不知道的闸，等于没有。
  - **可重入**：`upsertMarketContextBatch` 在事务内逐条 upsert，两层都过闸不死锁。
- 过闸的写路径：`MarketDailyStore.upsertDailyChunk` / `upsertMarketContext(Batch)`、`PrecomputedFactorStore.upsertFactors(Batch)` / `upsertTech(Batch)`、`FinDataStore.upsert`（`append` 复用）。
- `writeChunked(items, 500, op)`：长批量按 500 行分块，**块间释放写权** —— 总时长不变，短写最坏等待从"整批"降到"一块"。

**关键发现（如实记录）**：第一版并发测试（8 线程 × 60 行）即便**拔掉写闸也全绿** —— 轻竞争被 `busy_timeout=5000` 完全吸收，测试证明不了任何事。**已删除该测试**，改为 `WriteGateDiscriminationTest`，并逐个验证判别力（旁路写闸后重跑）：

| 用例 | 拔掉写闸后 | 判别力 |
|---|---|---|
| `gateSerializesWriters_maxConcurrentIsOne` | **失败（实测 max=12）** | ✅ **有**（定义性：观测同一时刻并发写者数，与时序/机器无关） |
| `highConcurrency_smoke_noLostRows`（16 线程 × 50 行，busy_timeout=100ms） | **仍通过** | ❌ **无**（SQLite 单行写极快，冲突在窗口内自行化解）→ 降级为冒烟，注释里写明 |

**结论口径**：写闸的必要性由**定义性断言**保证（SQLite 单写者语义），不由压力测试逼出。这条区别写进测试注释，避免后人误以为"并发测试绿了=串行化有效"。

**验证**：全 reactor `mvn -o test` BUILD SUCCESS；`data 159 / quant 135 / analyst 29 / app 75 = 398 passed`，0 failure，skip 2。

---

## 换库完成：H2 → SQLite（2026-11-04 · Phase 0 Day 3）

**目标引擎先验证，再切换**。新增 `SqliteCompatibilityTest`（6 例）在 SQLite 上直接跑**真实 store**，逐项确认后才发现两处真实阻塞：

**阻塞 1：`ALTER TABLE … ADD COLUMN IF NOT EXISTS`（SQLite 不支持）**
`FinDataStore.ensureTable()` 用它幂等补 `announce_date` 列 → SQLite 报 `near "EXISTS": syntax error`。
改为**方言自省**：`db.dialect().existingColumns(db, table)` 先查列清单，缺失才 `ALTER`。H2 与 SQLite 走同一条幂等路径，不依赖各自的关键字扩展。

**阻塞 2：`EXTRACT` / `DATEADD`（H2 专有日期函数）**
`FinDataStore` 的两个查询（`HISTORY_SQL`、`QUERY_LATEST_SQL`）用它们做财报可用性判定（防前视）。改写为 SQLite：
`EXTRACT(MONTH FROM d)` → `CAST(strftime('%m', d) AS INTEGER)`；`DATEADD('DAY', n, d)` → `date(d, '+n day')`；动态 lag → `date(d, '+' || :lag || ' day')`。
**验证方式不是"看 SQL 像不像"，而是行为断言**：披露日前查不到、披露日当天可查到（前视防护仍在）。

**切换（同一提交，不可分）**：

| 项 | 改动 |
|---|---|
| 依赖 | `org.xerial:sqlite-jdbc:3.53.4.0`（驱动纯 JVM 入口 + 各平台 native 打包在同一 jar，产物仍跨平台） |
| 连接串 | 单点定义 `StoragePaths.sqliteUrl()`：`jdbc:sqlite:…?journal_mode=WAL&busy_timeout=5000&synchronous=NORMAL&foreign_keys=ON`（**已实证生效**，见 `walAndBusyTimeout_takeEffectFromUrl`） |
| 生产 URL | `AgentConfigLoader.embeddedDefaults()`、`MarketDailyStore.jdbcUrl()` → SQLite，库文件 `store/fundamentals.db` / `store/market.db` |
| 用户名 | `PoolConfig` 要求非空 → 统一占位 `StoragePaths.SQLITE_USER = "sqlite"` |
| 测试 URL | `MarketDailyStoreTest`、`MarketDailyStoreDegradationTest`、`DiagnosisPipelineAssemblyTest` → SQLite |
| **删除** | `DbCompactHook`(130 行) + `DbCompactHookTest`(82 行) —— H2 MVStore 空洞专用（`SHUTDOWN COMPACT`）；SQLite 无此形态，改为 `ScheduledTasks.dbBloatWarn` 提示 VACUUM |

**发现（keep H2）**：`src/test` 下 4 个迁移工具（`MarketDailyMigrator` / `MergePrecomputedIntoMain` / `IndexUniverseCleanup` / `FactorIcAudit`）**保留 H2 URL** —— 它们读的是旧 H2 文件，正是 H2→SQLite 的数据搬运者；`MarketDailyMigrator` 已是"读 oldUrl(H2) → 写 MarketDailyStore.jdbcUrl(现 SQLite)"的正确形状。

**验证**：全 reactor `mvn -o test` BUILD SUCCESS；`data 156 / quant 135 / analyst 29 / app 75 = 395 passed`，0 failure，skip 2（app 少 2 为删除的 DbCompactHookTest）。SQLite 兼容性 6 例含：方言判定、`ON CONFLICT` 生效、BLOB payload 往返、TEXT 列回读、batch upsert、`DECIMAL`/行类型列、财报日期可用性、WAL/busy_timeout。

**遗留（Day 4）**：写串行化（单写者队列）。当前 `max-size=20` 多连接在 WAL 下读并发正常，但**并发写仍靠 `busy_timeout` 吸收**，尚未做队列化；批量预计算（`upsertFactorsBatch` 等）与采集写会竞争同一写锁。

---

## 换库第一步：7 处 H2 专有 MERGE 全部改为方言无关 upsert（2026-11-04 · Phase 0 Day 2）

**背景**：SQLite 不支持 H2 的 `MERGE INTO … KEY (…) VALUES (…)`，全仓 7 处可执行 MERGE 是换库硬阻塞。

**实测确认两条路都通**（先探测再改，不靠推断）：

| 引擎 | URL 判定出的 dialect | `upsertClause` 渲染 | 结果 |
|---|---|---|---|
| H2（当前，`MODE=MySQL`） | **mysql** | ` ON DUPLICATE KEY UPDATE v = VALUES(v)` | H2 在 MySQL 模式下**接受** ✅ |
| SQLite（目标） | sqlite | ` ON CONFLICT ("k") DO UPDATE SET "v" = EXCLUDED."v"` | SQLite 原生支持 ✅ |

关键发现：**`MODE=MySQL` 让 freeway 选中 `MySqlDialect`**，所以今天就能在 H2 上验证转换结果，不必等换库 —— 这让"改 SQL"与"换引擎"两个动作解耦，可分批验证。

**改动**（7 处可执行站点 / 4 文件，全部改为 `INSERT … VALUES (…) + db.dialect().upsertClause(conflictCols, updateCols)`）：

| 文件 | 站点 | 原 |
|---|---|---|
| `StoreFormat` | `app_meta` | `MERGE … KEY (k)` |
| `FinDataStore` | `fin_data`（17 列） | `MERGE_SQL` 常量 → `upsertSql(db)` 方法 |
| `PrecomputedFactorStore` | `precomputed_factors`、`tech_indicators` ×2 | 常量 + 内联串 → `upsertFactorsSql` / `upsertTechSql` |
| `MarketDailyStore` | `daily_chunk`、`market_context` | 内联串 |

批次写入（`db.batch(...)`）一并切换；测试里手工插损坏 payload 的 `insertRawChunk` 同步改。顺带更新 4 处已过时的 javadoc/注释提及。

**计数更正**：我先前说的"11 处 MERGE / 6 文件"是 grep 行数，**含 javadoc 散文与测试**；实际可执行 **7 处 / 4 文件**。现已 **0 处可执行 MERGE 残留**。

**验证**：`mvn -o compile` 通过；全模块 `data 150 / quant 135 / analyst 29 / app 77 = 391 passed`，0 failure，skip 2。

---

## 换库侦察：H2 专有 SQL 的真实面积（2026-11-04 · Phase 0 Day 2）

换库不止 MERGE。全仓扫 H2 专有构造，**原始命中数与真实面积差别很大**，逐个核实后：

| 构造 | grep 命中 | 真实情况 |
|---|---|---|
| `DATEADD` | 10 | **全在 `FinDataStore` 一处查询**（`HISTORY_SQL`，财报可用性对齐的 `CASE`） |
| `EXTRACT(` | 8 | **同上，同一处** |
| `CLOB` | 3 | DDL 列类型：`PrecomputedFactorStore` ×2、`MarketDailyStore` ×1 |
| `TOP n` | 2 | **假阳性**（`TIME_STOP` 等词形包含 `TOP `），无真实 SQL |
| `MERGE INTO` | 10 | 7 可执行（已改）+ 散文 |
| `AUTO_INCREMENT` / `IDENTITY` | 0 | — |

**结论：换库剩余 SQL 工作量 ≈「1 处日期密集查询 + 3 个列类型」，不是几十处。** 日期函数全部集中在一个 `CASE` 表达式里，改写面收敛。

**待办（换库同批完成，不可分离）**：
- `FinDataStore.HISTORY_SQL`：`EXTRACT(MONTH/DAY FROM d)` → `CAST(strftime('%m/%d', d) AS INTEGER)`；`DATEADD('DAY', n, d)` → `date(d, '+n day')`
- `CLOB` → `TEXT`（SQLite 无 CLOB 类型名，虽可兼容但显式化更安全）
- `MODE=MySQL` 从 URL 去掉，让方言判定落到 sqlite
- `sqlite-jdbc` 已确认在本地仓库（`3.53.4.0`），无需联网

**注意（不可提前做）**：日期函数改写会在 H2 上失败，因此**只能与"切 URL 到 SQLite"同一提交完成**；MERGE 转换因为双通，才能提前做。这就是 Day 2 只做 MERGE、不动日期函数的原因。

---

## 存储层降级护栏：损坏不再被当成"空行情"（2026-11-04 · Phase 0 Day 1）

**问题（数据正确性）**：`MarketDailyStore.validate()` 在 magic / **format version** / size / CRC 任一不符时返回 `null`，而 `decode()` / `decodeMatrix()` 把 `null` 折成空集合（`Map.of()` / `SnapshotMatrix.empty()`），公开读方法再包成 `Optional.of(空)`。三处调用方都以 `orElse(null)` 判断"是否需要回退/重算"——于是**损坏的一天被当成"这天确实没有股票"**：

- `KlineMarketDataAccess:132` 不再回退到逐股 K 线；
- `ScoringSignalProvider:294` 拿到空快照照常打分；
- `getAllChunkMatrices` 把损坏日塞成空矩阵，回测看到的是"全市场停牌"，而非数据缺口。

其中 **format version 不符完全无日志**（magic 不符亦然），升级后旧行读不出时，链路上没有任何一处会说话。

**改动**：

- `decode()` / `decodeMatrix()` 解码失败**返回 `null`**（不再折成空集合）——空集合重新只表示"这天真的没有股票"。
- `validate(payload, asOf)` 四种失败**各自打日志**；version 不符打 `ERROR` 并注明"该日需重采（新版本不兼容旧 payload），已按无数据处理以触发重算"；补 `rowCount < 0` 防护。
- `getDailyChunk` / `getDailyChunkMatrix` 改 `flatMap` + `decodeOrAbsent()`：行存在但解码失败 → `Optional.empty()` + `ERROR`（等价于"无数据"，上游自然重采）。
- `getAllChunkMatrices` / `getAllChunks` **跳过**损坏日（让调用方看见缺口），不再塞空矩阵冒充行情事实。

**契约变更**：`decode`/`decodeMatrix` 由"失败→空集合"改为"失败→null"。二者是 package-private，现有调用方全部走 `orElse(null)` 兜底，**无需改动**；但新增调用方必须区分 `null` 与空集合。

**验证**：新增 `MarketDailyStoreDegradationTest` 8 例（先跑 7 例失败复现缺陷，修后全绿），并更新 `MarketDailyStoreTest` 中两条旧契约断言（`chunkCodec_tamperedPayload_rejected`、`chunkCodec_matrixTamperedPayload_rejected`）。全模块离线测试：`data 142 / quant 135 / analyst 29 / app 65` 全部 BUILD SUCCESS（skip 2，为既有的外部服务不可达跳过），`mvn -o compile` 通过。

**遗留**：尚未接入"version 不符自动触发重采"的动作，当前只到"显式失败 + 可观测"；重采触发点留待 Phase 0 迁移工具落地时一并接线。

---

## 持仓持久化三处缺陷修复 + 账户下沉前的行为基线（2026-11-04 · Phase 0 Day 1）

账户下沉（多账户）会同时改 `WatchlistStore` / `PortfolioService` 的落盘路径，**改之前必须先把现有语义钉住**。补测试过程中在 `PortfolioService` 里发现三处真缺陷：

**缺陷 1（数据丢失）** `load()` 解析失败只 `LOG.warn` 后吞掉 → 内存回到 `INITIAL_CASH`、trades/holdings 清空，**下一次 `save()` 直接覆盖原文件**，持仓永久丢失。对照：`WatchlistStore` 早已有"备份 + 下次 save 前不覆盖"的护栏，此处一直缺。

**缺陷 2（静默不落盘）** 构造函数只 `resolve` 路径、**不建父目录**，而 `save()` 用 `Files.writeString`——父目录不存在即抛 `IOException`，被 catch 吞成 warn。实测表现：**交易成功、界面正常，但重启后全部丢失**（`PortfolioServiceTest.reload_preservesCashTradesHoldings` 首次跑即失败于此）。同时 `Files.writeString` 违反项目自己 `AtomicFile` 的注释约束（`store/` 不可丢，截断-重写会留半截 JSON——半截文件正是缺陷 1 的成因）。

**缺陷 3（估值算错）** `state()` 用各 lot 成本价的**算术平均**乘总股数，而非按股数加权。两笔股数差异大的 lot（5000 股 @100 + 约 2272 股 @110）实测偏差 **2290.56 元（0.23%）**。"先小仓试探、后加仓"是该产品的典型用法，偏差会随 lot 数扩大。

**改动**：

- 构造函数 `Files.createDirectories(file.getParent())`，创建失败打 `ERROR`（不再让落盘失败静默）。
- `save()` 改 `AtomicFile.writeString`（临时文件 + `ATOMIC_MOVE`），失败 `LOG.error`（原为 warn）。
- `load()` 解析失败 → 先 `Files.copy` 备份到 `portfolio.json.corrupt-<ts>.json`，打 `ERROR` 并说明"原件不会被覆盖直到下一次 save；请据此手工恢复"；备份失败时明确告警"下一次 save 将覆盖原文件"。
- `state()` 成本价改**按股数加权**（scale 4）。

**新增测试**：`PortfolioServiceTest` 9 例（买入建仓/持有与零仓位不成交/无持仓卖出不成交/US 免佣/持久化 round-trip/损坏文件必须备份/多 lot 加权估值/卖出口径记录/反复卖出清空）、`WatchlistStoreTest` 8 例（三市场播种与隔离/分文件落盘/update 增删去重/**空列表是合法状态不 reseed**/损坏备份且不覆盖原件/缺 `v` 视为 v1/落盘含版本与市场标记）。

**缺陷 4（本次一并修复，口径已定）** `execute()` 原对买卖都按 `alloc = cash × position%` 折算股数：买入用现金作基数合理，**卖出也拿现金作基数**，与"要卖出多少持仓"无关（仅受 `min(shares, sellable)` 兜底）。后果：满仓时现金很少，「SELL 50%」只卖出极少股数（实测 5000 股持仓下只卖 2272 股）。

**定案口径**：`position` 按方向不同——
- **买入**（BUY / OVERWEIGHT）= 占**可用现金**的百分比 → 股数 = `cash × position% / price`（不变）
- **卖出**（SELL / UNDERWEIGHT）= 占**现有持仓股数**的百分比 → 股数 = `持仓 × position%`；**持 5000 股 SELL 50% = 卖 2500 股**；超过持仓（如 150%）按可卖数量封顶，等价清仓，不产生负持仓

**未修（记录在案）**：`state()` 的持仓估值仍用**成本价**（加权后）而非最新市价——持仓期间 `pnl` 只反映"买入成本 + 已实现盈亏"，不反映浮动盈亏。这是既有设计（原注释写 "approximate valuation"），需接行情源才能真市值化，留给"组合风险"harness（Phase 2）一并处理。

**验证**：全模块离线测试 `data 150 / quant 135 / analyst 29 / app 77 = 391 passed`，0 failure，skip 2；`mvn -o compile` 通过。

---

## freeway 1.5.7 正式版切换（2026-11-02）

- **版本号 1.5.7-SNAPSHOT → 1.5.7**：根 POM 的 `freeway-parent` parent 与 `freeway.version`（`dependencyManagement` 统一继承，无残留）。
- **零适配成本**：对 6 个框架模块（commons/ioc/http/boot/flow/db）逐类对比正式版与 1.5.7-SNAPSHOT 的类清单（59/60/130/20/31/51 个）与公共 API 签名（javap 全量 diff）——**完全一致**，无类增删、无签名变化，本仓代码零改动。
- **正式版相对 10-29 快照包含的内部修复**（不进本仓代码）：1.5.7 审计修复（JSON 标量 getter 与 Coercer 同规则、EventBus 装配改造与能力收口、ConfigCascade 热重载 OVERFLOW、访问日志改 `HttpExchangeEvent` 观察者、h2 有界排空与错误体 JSON 统一、`Sql` 子句字段化、`OwnedTransaction` 生命周期统一、flow 深度迭代化与声明顺序无关性）、`ScopeSession` 作用域收敛、网格半开连接探测与拨号竞态修复。
- **验证**：`mvn -o compile` 通过；全量 `mvn test` BUILD SUCCESS。

---

## freeway 1.5.7-SNAPSHOT 适配（2026-10-29）

- **版本号 1.5.6 → 1.5.7-SNAPSHOT**：根 POM 的 `freeway-parent` parent 与 `freeway.version`（`dependencyManagement` 统一继承，无残留）。
- **破坏性变更仅命中一处**：`boot.internal.ConfigLoaderImpl` 删除、由 `ConfigCascade` 取代（`load(ClassLoader, String...)` 同签名）——`AgentConfigLoader` 改为 `ConfigCascade.load(loader, args)`，类文档 `{@link}` 同步。
- **其余删除/迁移零命中**（本仓未引用）：`AppStartedEvent`/`AppStoppingEvent` → `AppLifecycleEvent`、`AccessLogFilter` → `AccessLog` 事件、`ExchangeMetaDefault` → `ExchangeMetaImpl`、http2 `hpack.*` 包上移、`scoped.DeferScope`/`ScopedCache$Session` → `ScopeSession`、`flow.NamedTaskHandler`/`PlantUmlDisplay*` → `PlantUmlSubject`/`Ref`、`FlowEngineDefault$IterationDomains` → `JoinDomains`、`route.PathJoiner` 删除。`ioc` 模块零类变化。
- **语义契约未变**：`AppConfig.keys()`、`UnknownKeysHook` 源码逐字未改（`AgentConfigLoaderTest` 4 例绿）；`LogKeys` 仅新增 `classLoadKeys()` 辅助（`color`/`mdc`/`caller.info` 在配置文件中声明会被点名，本仓未声明）。
- **验证**：`mvn clean compile` 零改动通过；全量 `mvn test` BUILD SUCCESS（含此前偶发的 `BaiduKLineClientTest`）；启动冒烟 `healthz` ready、独立日志文件（scheduler/backtest-trade）正常创建、light 诊股 3m36s 出结果（7 位分析师零失败）、momentum 回测跑通且交易流水完整。
- **遗留**：启动仍有一条 `HealthCheck` 双绑定 WARNING（框架 + 应用各注册一个，1.5.6 起 `BindingIndex` 提示；`healthz` 功能正常，待框架收紧注入前处理）。

---

## value 策略各周期回测（2026-10-19）

数据修复（edd04aa）后、现行基线上的 value（逆向价值）策略全周期测量（12 起点平移
网格 + 5 年度窗口 + 全程，终点统一 2026-10-16；原始 JSON 在 `/tmp/value_grid/`）：

| 维度 | 结果 |
|---|---|
| 全程 2022-10-01→2026-10-16 | +69.07% / 夏普 0.63 / 回撤 20.0% / 15 笔平仓 / 胜率 67%（基准 +18.53%） |
| 12 起点合计 | +610.4pp；10 盈 2 亏（2024-04-01 −15.80%、2026-01-02 −6.50%） |
| 5 窗口 | 2022Q4 −1.16 / 2023 +12.67 / 2024 +25.29 / 2025 **+47.53** / 2026 −9.68（3/5 盈利） |

- 全程与 aigu 几乎打平（+69.07% vs +66.03%）且**回撤更低**（20.0% vs 28.3%）；
  12 起点合计 +610pp 高于 aigu 的 +469pp。
- 唯一亏损起点 2024-04-01（−15.80%，同期基准 +28.12%）：2024Q2 风格不利价值池；
  2026-01 起点 −6.50% 反而跑赢基准 2.8pp（熊市少亏）。
- 2026 窗口与 aigu 同为亏损（−9.68% vs −9.40%）——年初弱势是策略共性。
- 换手极低：全程仅 15 笔平仓（aigu 37 笔）；笔数口径 = 平仓数（建仓不在 trades 列表）。

---

## 强势突破型：第一方命名 + 两次收紧实验（2026-10-21）

把 2026-10-20 审计出的**真实打法写成自己的策略**：此前该打法挂在"艾古"名下（`aigu`），
但语义审计证明它与艾古原义（长期横盘→阴出→阳现）不是一回事，而它的收益来源是
"放量突破确认 + 骑强势结构"。借用他人理论名会让后续决策建立在错误的模型上。

### 命名与身份

- **显示名**：`艾古型(续涨)` → **`强势突破型`**；描述改为"量价突破确认：放量突破(逆击)
  + 路线图非出货/退潮 + 无空头杀伤 + 质量底线"。
- **id 仍为 `aigu`**：它出现在历史回测结果、CLI 参数、配置与磁盘缓存文件名里，
  改名会打断既有对照；语义载体是显示名与文档。
- 正式结构写入 `docs/strategy-design.md`「强势突破型策略」节：**在路线图的任何非出货/退潮
  阶段（吸筹20/试盘40/洗盘60/主升80），只要出现放量突破确认就买**；回调腿是可选加分项
  （实测入场群体约 84% 的 20 日腿是上涨、无回调）。

### 路线图窗口敏感性：阶段贡献是**累加**的（全程回测）

| 路线图窗口 | 收益 | 夏普 | 回撤 | 笔数 | 胜率 | vs 基线 |
|---|---|---|---|---|---|---|
| **[15,80]（基线）** | **+66.03%** | 0.61 | 28.3% | 37 | 70% | — |
| [40,80]（去掉吸筹20/蓄势25） | +19.55% | 0.21 | 24.2% | 28 | 64% | −46pp |
| [55,80]（再去掉试盘40） | −23.17% | −1.10 | 26.0% | 7 | 29% | −89pp |
| [15,45]（去掉洗盘60/主升80） | +28.88% | 0.31 | 29.3% | 30 | 63% | −37pp |

→ **两端都不能收窄**：现行门控允许在**低位（吸筹/试盘）与高位（洗盘/主升）两端**都买，
只要有放量突破确认；把它约束成"某个具体阶段/某个具体形态"（无论哪一端）都会显著减益。
这也解释了"艾古基座反转"与"新高+横盘"两条形态路线为何都不成立。

**回调腿设为必要条件（`AIGU_PULLBACK` 阈值 40/55/70 三档）结果逐位相同**（−23.17% / 7 笔）
→ 在 [55,80] 窗口下，绑定约束是**路线图窗口**而非回调阈值；回调腿不是这条策略的区分项。

### 新增

- 因子 `AIGU_PULLBACK`（缩量回调质量：近 20 日回调深度 + 段内缩量 + 不破位）——
  把逆击分里"回调部分"从可选加分项提成独立可测项（供收紧实验与将来研究用）。
- 策略插件 `pullback`（"强势回调续涨"实验通道：路线图限高位 + 回调腿必需）——**已否决**，
  保留为研究设施（阈值可逐次回测覆盖）。
- `StockScore` 增 `aiguPullback`；`RecommendationService` 的字段顺序错位一并修正。

---

## 艾古理论量化方案：基座→阴出→阳现（2026-10-20 下午）

继同日「语义审计与正名」之后，把艾古原义的入场结构**量化成可测因子 + 可回测门控**，
用回测逐步收敛。方案全文见 `docs/aigu-theory-quant.md`。

### 三个新测量因子（`AiguPatternMetrics` → `FactorEngine`）

| 因子 | 含义 | 口径 |
|---|---|---|
| `AIGU_BASE` | 基座质量 | 阴出腿**之前**最长的横盘段：振幅 ≤18% + **回归斜率漂移** ≤ 振幅一半 + 量能萎缩 |
| `AIGU_BEAR` | 阴出质量 | 杀跌腿：深度 + 缩量 + 衰竭（末段量枯竭 / 谷底长下影） |
| `AIGU_STRIKE` | 阳现质量 | 放量突破（参照位=基座上沿优先）+ 必须发生在阴出**之后** |

**测量顺序即语义**：先定"最近一段下跌腿"（阴出），再在**它之前**找横盘段（基座）。
反过来先找基座，一段 15% 的下跌本身也落在窄幅带内，会把阴出吞掉（第一版实测缺陷：
基座 119 根 → 42 根）。基座判漂移用**回归斜率**而非端点净变动——三角振荡的端点差
可达整个波段宽度，斜率对振荡≈0、对单边≈漂移率。

### 三个门控模式（策略插件）

| 模式 | 策略 id | 买入条件 |
|---|---|---|
| 现行（基线，行为不变） | `aigu` | 五条件合取 |
| 基座反转（用户读法 / 原著下篇二、三、十章） | `aigu-base` | 基座 ∧ 阴出 ∧ 阳现 ∧ 路线图∈低位 ∧ 空头≤30 ∧ 基本面≥60 |
| 新高+横盘（原著中篇十八/十四章） | `aigu-nhb` | 基座 ∧ 阳现 ∧ 路线图∈[55,80] ∧ 空头≤30 ∧ 基本面≥60 |

两个实验通道与 `aigu` **共用同一套因子权重**（综合分与缓存指纹一致）→ 对比只隔离门控。
阈值可逐次回测覆盖（`?baseMin=&bearMin=&strikeMin=`），覆盖值落进 `BacktestConfig`
与结果 JSON → 标定不需重编译且可复现。

### 实测分布（2026-10-20 全市场 4963 只）——阈值按分位数定，不拍脑袋

| 因子 | p50 | p90 | ≥60 | ≥40 |
|---|---|---|---|---|
| 基座 | 0 | 34 | **61（1.2%）** | 327 |
| 阴出 | **65** | 91 | 4357（87%） | 4871 |
| 阳现 | 23 | 55 | 430 | 984 |

- **基座极其稀缺**（p90 仅 34）——印证"长期横盘"的稀有性，也是用户读法与现行实现的
  分水岭。
- **阴出因子当前过宽**（87% 的股票 ≥55）：它测的是"近 120 日高点→其后低点"，多数股票
  都有一次回落 → 区分力不足。下一轮应加"相对基座高度"的约束（回撤 ≥ 基座振幅一半）。
- 三件套同时达标的股票数：阈值 60/55/60 → 2 只；50/45/50 → 16 只；40/35/40 → 46 只。

### 阈值标定 + 12 起点网格结论：**未通过（否决）**

全程回测标定（2022-10-01→2026-10-16，现行基线 +66.03% / 夏普 0.61 / 回撤 28.3% / 37 笔）：

| 变体（基座/阴出/阳现 + 路线图窗口） | 收益 | 夏普 | 回撤 | 笔数 | 胜率 |
|---|---|---|---|---|---|
| 30/30/30 + [15,45] | +72.24% | 0.79 | 16.7% | 31 | 74% |
| 30/30/30 + [15,25] | −19.44% | −0.51 | 32.7% | 20 | 45% |
| 40/35/40 + [15,45] | +32.76% | 0.39 | 19.2% | 25 | 76% |
| 40/35/40 + [15,25] | −19.92% | −1.06 | 23.1% | 6 | 17% |
| 50/45/50 + [15,45] | +8.92% | 0.03 | 15.5% | 17 | 71% |
| 60/55/60 + [15,45] | −11.69% | −1.08 | 16.1% | 4 | 25% |
| **控制组 10/10/10 + [15,45]**（三件套≈恒真） | +28.88% | 0.31 | 29.3% | 30 | 63% |
| 新高+横盘分支 `aigu-nhb` 30/30 + [55,80] | +11.59% | 0.09 | 23.3% | 25 | 60% |

**控制组给出因果归因**：把三件套放到"恒真"（10/10/10），只把路线图窗口从现行
`[15,80]` 收紧到 `[15,45]`（并去掉"逆击≥50"），收益就从 **+66.03% → +28.88%（−37pp）**
→ **现行门控的收益主要来自"放行高位阶段（洗盘回踩/主升）"，也就是"骑在强势结构上"**，
而不是来自"基座/阴出/阳现"三件套。

**两条语义发现**：
1. **路线图窗口是决定性的**：窗口 [15,25]（吸筹/蓄势，阶段判据要求**缩量**）与"阳现=**放量**突破"
   语义互斥 → 只剩 6~20 笔 → 全线亏损；放到 [15,45]（含试盘拉升=放量突破的阶段）才成立。
   **任何"阳现"型门控都不能配"缩量阶段"的路线图窗口。**
2. **越严越差**（60/55/60 → 4 笔、−11.69%）→ 三件套判别力有限；且"阴出"因子过宽
   （87% 的股票 ≥55，它测的只是"近 120 日高点→其后低点"），需补"相对基座高度的比例"约束。

**12 起点平移网格（候选 30/30/30+[15,45]）→ 未通过，否决**：

| 起点 | 新 | 基线 | Δpp | 起点 | 新 | 基线 | Δpp |
|---|---|---|---|---|---|---|---|
| 2022-10-01 | +72.24% | +66.03% | +6.2 | 2024-07-01 | +3.13% | +17.17% | −14.0 |
| 2022-11-01 | +11.43% | +97.71% | **−86.3** | 2025-01-02 | −7.16% | +22.93% | −30.1 |
| 2023-01-02 | +38.21% | +34.26% | +3.9 | 2025-04-01 | +19.55% | +69.00% | **−49.5** |
| 2023-04-03 | −7.90% | +47.24% | **−55.1** | 2025-07-01 | −5.37% | +12.30% | −17.7 |
| 2023-07-03 | +5.61% | +83.81% | **−78.2** | 2026-01-02 | −5.77% | −11.32% | +5.5 |
| 2024-01-02 | +19.98% | +1.88% | +18.1 | **合计** | **+168.4pp** | **+469.0pp** | **−300.6** |
| 2024-04-01 | +24.41% | +28.03% | −3.6 | 判定 | **改善 4 / 持平 0 / 回退 8 → 否决** | | |

**全程 +72.24% 是"单起点路径运气"**——与 2026-10-19「弱形态亏损退出」单起点 +98% 属同一类陷阱。
结论：按当前量化口径，**"长期横盘 → 阴出 → 阳现"门控不能替代现行门控**：现行门控
（强势股回调续涨）的超额正来自"骑在强势结构上"，强改成基座反转会拆掉它
（回撤确实更小 16.7% vs 28.3%，但收益只剩 1/3）。实验通道保留为研究设施，
**不是候选生产策略**。

### 顺带修的两个缺陷

- `RecommendationService.parseScoreLine` **字段顺序错位**：bearStrike 传给了 roadmapStage、
  roadmapStage 传给了 consolZone → 荐股侧的路线图/空头字段读到别的值（按 StockScore
  声明顺序对齐）。
- `AiguPatternMetrics.base()` 每次调用分配 250 长度前缀和数组 → 回测路径 480 万次调用
  把 GC 拖垮（单次回测 7 分钟 → 70 分钟）；改为直接循环后回到 7 分钟。

### 回归验证

- **现行基线逐位复现**：全程 2022-10-01→2026-10-16 = **+66.03% / 夏普 0.61 / 回撤 28.3% /
  37 笔**（新因子权重为 0，不影响综合分；现行门控行为不变）
- 全量测试 354 项 0 失败（新增 `AiguPatternMetricsTest` 4 项 + `AiguPatternTest` 模式门控 3 项）

---

## aigu 语义审计与正名（2026-10-20）

**问题**：用户指出"aigu 形态都是先有了一大截涨幅然后下跌，而不是长期（半年以上）横盘后再
下跌"，并提出艾古原义应是**长期横盘 → 下跌（阴出）→ 逆击（阳现）= 入场信号**。
审计结论：**当前实现执行的确实是"强势股回调续涨"，与该读法不是一回事**。

### 代码层证据（4 处）

| # | 事实 | 位置 |
|---|---|---|
| 1 | **"阴出"只是可选加分项**：逆击分 = 回调深度（0-30，仅 20 日腿下跌才给）+ 突破力度（20+突破幅度×20）+ 量能确认（0-30）；没有回调时后两项合计可超 50 分 → **纯动量突破即过门** | `FactorEngine.counterStrikeIntensity` |
| 2 | **"突破"参照物是 20 日回调期高点**——上升趋势里即"创新高" | 同上 `resistanceHigh` |
| 3 | **横盘几乎不参与**：CONSOL_ZONE 权重 0.03、检测窗口 60 日、且要求"地量" | `AiguStrategyDef` + `consolidationZone` |
| 4 | **路线图门控放行高位**：`[15,80]` 含 60=洗盘回踩（250 日位置 >70%）与 80=主升；叠加 MOMENTUM 0.17 + WAVE_POSITION 0.30（红3主升 raw=70 → 97 分，与"横盘"同档） | `roadmapStage` + `AiguPattern` |

### 数据层证据

- **今日实盘重算逆击分**：选中的 600398(61) / 600269(62) **回调分均为 0**（20 日腿 +4% / +3%，
  即无阴出），分数全部来自"突破+量能"；被拦下的爱丽家居逆击 30（有阴出 −13% 但无阳现）→ 不过。
- **回测全程 37 次入场画像**：250 日位置 ≥70% **57%**、<30% 仅 5%；入场前 120 日涨幅 >15% 62%；
  **有半年以上长期基座的仅 1/37**；约 84% 的入场前 20 日腿是上涨（即无"阴出"）。
- **今日选股**：综合分 TOP10 清一色"半年涨 70~100% 后下跌"（爱丽家居 +100%、九州一轨 +95%、
  蓝盾光电 +72%、美盈森 +70%）——"涨了一大截"的观察属实；但真正被选中的 600269 赣粤高速
  恰是教科书形态（250 日位置 19%、118 根K线半年基座）。

### 决策：维持现状但正名（不改行为）

- **不改行为**：当前实现虽偏离艾古原义，但**实测是赚钱的**（全程 +66.03% / 夏普 0.61 /
  胜率 70.3% / 37 笔），是一套有效的强势股续涨系统；强行改造会作废既有基线与调优结论。
- **正名（本次改动）**：`AiguStrategyDef.LABEL/DESCRIPTION`、`StrategyDef.AIGU` 描述、
  `AiguPattern` 类 javadoc 新增"语义边界"、`FactorEngine.counterStrikeIntensity` 口径说明、
  `AiguStrategy` 类注释、`Observer` 节点口径边界、`docs/strategy-design.md` 新增"语义边界"
  小节、`AGENTS.md` 新增一条——**策略 id `aigu` 与全部行为保持不变**。
- **风险提示写进代码与文档**：不要按"长期横盘→阴出→阳现"的纪律要求本策略（会误判持仓与空仓）。

### 待办（若将来决定改造为基座反转语义）

改造点已定位——属**行为变更**，必须按协议重跑 12 起点网格 + 5 窗口（12/12 不回退）才可采纳：

1. **逆击改口径**：要求存在 ≥120 日窄幅基座，突破**基座上沿**而非 20 日回调期高点；
   并把"阴出"（基座内的下跌腿）从可选加分改为**必要条件**。
2. **横盘因子提级**：窗口 60→120/180 日、放宽"地量"要求、权重 0.03 → 进入**门控**
   （而非只做连续权重）。
3. **门控加位置上限**：如 250 日位置 ≤ 0.6，挡住"高位洗盘续涨"。
4. **注意历史坑**：2026-10 试过"双路径"（并入一路横盘蓄势 `consolZone≥20`）并回滚——回滚
   原因是**槽位挤占**（横盘票把已确认突破票挤出候选位，+67.86%→+28.17%），**不是"横盘无用"**；
   基座版从未作为**替代路径**被测过。

---

## 艾古选股并入实际买入条件 + market_context 回撤字段静默归零修复（2026-10-20）

### ① 选股并入实际买入条件（新增 `/api/selection/aigu`）

此前 aigu 的"选股"只按 `aiguScore ≥ 50` 过滤（`/api/batch/scores?strategy=aigu`），
给的是**分数排名**而非"策略会买的名单"——两者差着逆击/空头/路线图/基本面四道闸。
只给分数不给理由的名单不可行动：用户无法判断该买哪只、为什么这只没进名单。

- **唯一事实源** `AiguPattern`（`com.jujin.agent.quant`）：五条件合取 + 弱势区门槛
  + 逐条失败原因。`AiguStrategy`（回测）改为委托它，两端口径不再可能漂移。
- **`GET /api/selection/aigu?date=&limit=`**：返回
  `selected`（形态全过 = 策略真会买的）+ `rejected`（分数最高但被闸门拦下的，
  附未满足条件名）+ 生效门槛/弱势区/市场上下文（择时分、基准 60 日回撤）。
- **`/api/batch/scores`** 每条评分同步带 `aiguPattern`/`aiguFail`，响应级带
  `aiguGate`/`aiguWeakZone`；`bin/topscore.sh aigu` 与 CLI
  旧 CLI 的 `batch --scores --strategy aigu` 同步展示（顺带修掉 CLI 对 aigu 落到
  valueScore 的分支缺失）。
- 实测（2026-10-20，弱势区门槛 55，候选池 1732 只）：**综合分 TOP10 全部过不了
  形态闸**（9 只卡在"多头逆击"），真正可买仅 2 只——此前只看分数会误买 10 只。

### ② market_context 回撤字段静默归零（数据正确性缺陷）

`MarketContextEntity.drawdown60d` 与列 `drawdown_60d` 名字对不上：读侧按
`camelToSnake(属性名)` 匹配列标签，而 `camelToSnake("drawdown60d")` =
`"drawdown60d"`（数字边界不插下划线）≠ `"drawdown_60d"`，匹配不上即**静默取默认 0**。
**整个回测窗口的基准 60 日回撤一直是 0**，波及三处：

- `TimingPolicy.CONTRARIAN` 目标持仓数分档（value/aigu：常态 3 / 轻度回撤 4 / 深熊 5）
- `AiguStrategy` 弱势区门槛（回撤 >15% → 门槛 50→55）——回撤腿此前从未触发
- `PortfolioManagerImpl.deployMultiplier` 新仓规模（回撤 >15% → 0.75x；>25% → 1.5x）

修复 = `@Column("drawdown_60d")` 显式点名 + **补回 round-trip 断言**（原测试写了
0.12 却不断言，缺陷因此漏网）。修复后弱势区判定恢复（2026-10-16 上下文：
择时分 28.0 / 回撤 17.25% → 门槛 55）。

**修复前后对照**（全程 2022-10-01→2026-10-16，修复后复跑）：aigu +66.03% / 夏普 0.61 /
回撤 28.3% / 37 笔、value +69.07% / 0.63 / 20.0% / 15 笔、momentum +81.15% / 0.62 /
31.1% / 150 笔——**三条策略与修复前逐位相同，已记录的基线继续有效**。原因：三条策略的
实际建仓日（aigu 26 个 / momentum 50 个 / value 9 个）对应的基准 60 日回撤全部 ≤ 7.5%，
从未越过 15%/25% 分档，dd 依赖分支一次都没触发。**缺陷是潜伏的**：一旦在弱市窗口建仓
即会失真（回撤恒 0 → 弱势区门槛不触发、逆向分档不抬仓、新仓规模不收缩）。

---

## aigu 换股审视死通道移除（2026-10-19 下午）

退出调优轮清理：`AiguStrategy` 换股审视通道整链移除（审视块 + `findBetter` +
aigu 的 `reviewInterval`/`replaceDelta` 参数）——`replaceDelta=50` 的评分差实际不可达，
`reviewInterval` 60/30/90 回测结果逐位一致，为纯死代码。`ExitReason.RANK_DECLINE`
枚举与 `reviewInterval`/`replaceDelta` 参数本体保留（garp/momentum 仍在用）。
行为零变化（通道从未触发），基线数字不变。

---

## aigu 退出逻辑调优：空头逆击阈值 60 → 62（2026-10-19 下午）

上一节数据修复后 aigu 连续口径首次跑赢基准（+25.39% vs +18.53%）。本节在其干净数据上
**只调退出**（选股/入选条件不动，保持"艾古形态驱动"哲学）。结论：`AiguStrategy.BEAR_EXIT`
60 → 62 —— 全程 +25.39% → **+66.03%**，夏普 0.27 → **0.61**，回撤 34.3% → **28.3%**，
12 起点平移网格 11 改善 1 持平 **0 回退**。

### 方法论修正：单起点连续运行同样会过拟合

上节确立了"窗口制偏乐观、以连续运行为主指标"。本轮实测发现**单起点连续运行也是单一
路径样本**，按它调参可以刷出极漂亮且完全不可复制的数字：

- 实验通道（临时搭建、未提交）：`/tmp/aigu_variant.properties` 覆盖退出参数
  （`StrategyParams.aigu()` 与 AiguStrategy 同源读取，免重启逐轮热切换）+ 环境变量冻结
  评分缓存指纹（跨重启复用，连续回测 ~17s/轮），支撑数百轮变体扫描。全部对比在同一份
  评分缓存下进行，变体间唯一差异是退出参数。
- **反例①「弱形态亏损退出」**（浮亏 >18% 且综合分 <50 离场）：单起点全程 **+25.39% →
  +98.35%**（夏普 0.82），阈值邻域连续稳定（16/18/20/22/25% → +60/+98/+99/+100/+40），
  单看全程堪称完美。但 **7 起点平移网格中 6 个变差 11~63pp**（2025-01 起点 +15.4% →
  −19.7%、2023-07 起点 +83.8% → +21.1%），**2026 窗口 −8.88% → −26.53%**。单起点
  +98% 是路径运气。**否决。** 对照组"纯 −18% 止损（无评分条件）"单起点 −10.54%，
  说明该变体的表面收益来自评分条件的偶然时序，与硬止损同源。
- **反例② 硬止损**：`hardStop=true, stopLoss=0.20` 单起点 **−8.84%（−34.2pp）**，
  74 笔中 63 笔 STOP_LOSS 新增、全部砍在深亏（峰值 0%），干净数据下再次确认为负优化。
- **现行调优协议（此后沿用）**：**12 起点平移连续运行**（2022-10 / 2022-11 / 2023-01 /
  2023-04 / 2023-07 / 2024-01 / 2024-04 / 2024-07 / 2025-01 / 2025-04 / 2025-07 / 2026-01
  起，统一终点 2026-10-16，起点间隔 ~2 个月覆盖不同相位）+ 5 个年度窗口；
  **要求 12/12 起点不输基线**（minimax 无回退）方予采纳；单起点全程数字只作参考。

### 阈值扫描（12 起点收益合计，单位 pp）

| bearExit | 12 起点合计 | 起点回退 | 全程（2022-10 起） | 备注 |
|---|---|---|---|---|
| 60（基线） | +354.3 | — | +25.39% / 夏普 0.27 / 回撤 34.3% | — |
| 61 | +450 | 0 | +66.0% | 2023-01 起点 +15.1 |
| **62（采纳）** | **+469** | **0** | **+66.03% / 夏普 0.61 / 回撤 28.3%** | 2023-01 起点 +34.3 |
| 63 | +424 | 1（2023-04 −37pp） | +66.0% | — |
| 64 | +459 | 1（2023-04 −37pp） | +86.0% | — |
| 65 | +469 | 1（2023-04 −37pp） | +86.0% | 63-65 行为同档 |

- 61-65 均为正贡献；差异集中在个别路径的量化步进（bearStrike 为连续分，60-65 逐点）。
  **62 为"合计最高且 12/12 无回退"的 minimax 取值**（61 亦无回退但合计较低），故采纳。
- 5 窗口（62）：+10.21 / **+15.24** / +22.37 / +17.63 / −9.40（基线 +8.31 / +21.30 /
  −8.88）——2023 +6.9pp，2025 −3.7pp，2026 微降 0.5pp。
- 同轮否决：scoreFloor 35/45、bearExit ≤55 或 ≥63、无人区 150/200/365 天、
  移动止盈 25/12 或 35/20、阶梯止盈 40/80 或 35/70（单独使 2024 窗口 −6.5pp）、
  停滞退出（60 天/亏损 −12%）、弱形态亏损退出（上述反例①）。
- **发现：换股审视为死代码**——`replaceDelta=50` 要求候选评分比持仓高 >50 分，实际不可能
  发生（评分区间 0-100，常态 40-70），`reviewInterval` 60/30/90 三档结果逐位一致。
  留待后续单独处理（或实现合理差值、或移除该通道）。

### 回归防护与验证

- 全量测试 **344 项 0 失败**（Data 134 / Quant 116 / Analyst 29 / App 65，跳过 2）；
  BEAR_EXIT 变更不影响单测断言（无测试固定 60）。
- 最终验证在**无任何实验脚手架**的干净代码上复跑（真实指纹、冷缓存、无环境变量），
  与脚手架期测量**逐位复现**：

| 项 | 结果 |
|---|---|
| 全程 2022-10-01→2026-10-16 | +66.03% / 夏普 0.61 / 回撤 28.3% / 37 笔 / 胜率 70.3% |
| 起点 2023-04-03（63-65 的回退路径） | +47.24% / 夏普 0.50 / 回撤 34.0% / 31 笔 / 胜率 68% |
| 起点 2024-04-01 | +28.03% / 夏普 0.47 / 回撤 22.1% / 21 笔 / 胜率 62% |
| 窗口 2023 | +15.24% / 夏普 0.87 / 回撤 10.8% / 5 笔 / 胜率 100% |
| 窗口 2025 | +17.63% / 夏普 0.76 / 回撤 17.1% / 5 笔 / 胜率 100% |
| 窗口 2026（至 09-30） | −9.40% / 夏普 −0.37 / 回撤 29.7% / 6 笔 / 胜率 67% |

---

## K 线数据正确性修复 + 全量重算重跑（2026-10-19）

起因：复权口径收敛后做数据体检，发现**非交易日 K 线行**长期留在日线上（写盘管线旧缺陷，
现行写入路径已不再产生），并牵出周/月线口径错位、交易日历缺表、聚合周期量能闸门静默
丢弃三类缺陷。**全部修复 + 重跑**。备份：`~/.jujin-agent/backup/kline-20261019/`
（daily 1,119 + wm 10,552 文件 + 被删行原始 56 字节记录 `removed_rows.jsonl`）。

### 缺陷与修复

| # | 缺陷 | 量化 | 修复 |
|---|------|------|------|
| 1 | 日线含非交易日行（旧管线把"周线值 ± 1 天"混进日线；读路径再乘复权因子 → 复权后假跳变，如 688360 真实 26.73 → 04-29 脏行后 3.27 → 9.52） | **24,086 行 / 1,119 只**（2011–2026；回测窗口内 22,165 行 / 1,059 只） | 按"指数日历并集"逐行清理（原子写 + 与备份逐行字节校验零差异），被删行全量留档 |
| 2 | 周/月线口径错位（同日期收盘与日线比值异常） | 周线 197 只 / 月线 884 只 | 全市场重建：删旧 `_W`/`_M` 后用 `aggregate(原始价日线)` 重写 |
| 3 | `weekKey` 混用 `WEEK_BASED_YEAR` + **`ALIGNED_WEEK_OF_YEAR`**（对齐周 ≠ ISO 周，跨年错位） | 2023/2025/2026 年周线错位；5,219 只周线仅覆盖近 3 年 | 改为真 ISO 周键（与 `TechnicalSummary.computeWeekly` 的 `YYYY-'W'ww` 一致） |
| 3b | 同类错位另有两处：`TechnicalSummary.computeWeekly` 用 `DateTimeFormatter("YYYY-'W'ww")`（`Y/w` 依 Locale 的 WeekFields，en_US 周日起首）；`SinaKLineAdapter.aggregate` 亦用对齐周 | 年边界聚合可能错位（fallback 写盘 / feed 展示） | 三处统一为显式 ISO 键（`WEEK_BASED_YEAR` × 100 + `WEEK_OF_WEEK_BASED_YEAR`） |
| 4 | `derivePeriodFromDaily`（Backfill + MarketDataGatewayImpl 兜底）用 `query()`（前复权）当原始价写盘 → 双重缩放 | 197 周线 / 884 月线口径异常的主因 | 改 `queryRaw()` |
| 5 | `KlineStore.sanitize` 只丢周末行，节假日行可写入 | 2024-02-09、2024-04-04 各约 900 只 | 增 CN 显式假日硬闸（2021–2029 编表区间内，区间外不误杀） |
| 6 | 聚合周期量能闸门沿用单日上限 → 高成交股票周/月 bar 被静默整批丢弃 | 688981 月线 76/76 全丢、周线 195/317 | 上限按周期放大（周 ×6、月 ×26），日线闸不变 |
| 7 | `TradingCalendar` 缺 2021 整年 18 个休市日、缺 2026-02-23（春节连休尾）、误标 2026-04-07（真交易日） | 预计算把休市日当交易日 → 因子表 19 个垃圾日期；回测漏 2026-04-07 | 补 18 + 1、删 1（指数 K 线实证） |
| 8 | H2 垃圾日期行（历史运行残留） | 因子 **223,499** 行 / 技术 **26,358** 行 / `daily_chunk` 193 天 / `market_context` 523 天（含 2020 年） | 按日历删除；重跑后因子/技术各 **1,400 天**、chunk/context 与日历完全一致 |

清理后全市场校验：日线非日历行 **0**；周/月线日期集合与"日线 ISO 周/月聚合"**全部 5,450 只一致**；
抽样 300 只 OHLC 聚合值与日线推导一致；同日期收盘口径异常 **0**；周线覆盖由 2023-10 起扩展至完整日线区间。

### 重跑（修复后数据 + 重算因子/技术指标，非交易日期生效）

| 口径 | 旧（污染数据） | **新（修复后）** | 基准 |
|------|---------------|-----------------|------|
| 2022Q4 | +10.21%（2 笔） | **+10.21%**（2 笔） | +2.63% |
| 2023 | +8.31%（5 笔） | **+8.31%**（5 笔） | −7.42% |
| 2024 | +29.29%（12 笔） | **+22.37%**（14 笔） | +5.46% |
| 2025 | +20.60%（8 笔） | **+21.30%**（6 笔） | +30.39% |
| 2026（至 09-30） | +9.05%（12 笔） | **−8.88%**（8 笔） | −0.41% |
| **连续 2022-10-01 → 2026-10-16** | +11.39% / 夏普 0.11 / 胜率 55.9% | **+25.39% / 夏普 0.27 / 回撤 34.3% / 34 笔 / 胜率 61.8%** | **+18.53%** |
| momentum 同区间 | +63.42%（157 笔） | **+81.15%**（150 笔） | +21.12%（399006） |

- **连续口径首次跑赢基准**（+25.39% vs +18.53%）：此前"连续跑输买入持有"是污染数据下的假象。
- **窗口盈利 5/5 → 4/5**：2026 窗口由 +9.05% 翻为 −8.88%——旧结果的主要盈利仓（002916
  +55.6/+49.7、002463 +39.4）在新数据下不再入选，而旧结果中途入选的 688195（污染 164 行）
  等已剔除；2024 窗口 29.29%→22.37% 同理（12→14 笔，交易结构变化）。
- 基准收益差异（+17.96%→+18.53%）已解释：旧运行误把 2026-02-23（休市）当迭代日、漏掉
  2026-04-07（真交易日），基准净值序列整体错位一天。
- 变化不全是 K 线修复：稀疏源缓存（新闻/资金流/两融/一致预期）在两次运行间也有更新；回测对
  `GROWTH_ACCEL`/`PEG` 做实时补算（二者权重 0，不在 aigu 评分内，对本表无影响）。跨数据口径
  的数字不可直接对比（沿用既有约定）。

### 回归防护

- `KlineStoreTest` +2（节假日硬闸 / 聚合周期量能闸）、`TradingCalendarTest` +2（2021+2026 修正 /
  显式假日 API）、新增 `TencentFqKLineAggregateTest` 2 项（ISO 周跨年聚合 / 月聚合）、
  `TechnicalSummaryWeeklyTest` 1 项（ISO 周跨年聚合）。
- 全量测试 **344 项 0 失败**（Data 134 / Quant 116 / Analyst 29 / App 65，跳过 2）。

---

## 远端"逐日采集因子接入"合并 + 基线再复验（2026-10-16）

> ⚠️ 本节的 5 窗口数字取自**含污染 K 线**的数据，已被 2026-10-19 修复轮取代（见上）。

合并远端 2 个提交（`f308ca0` 一致预期/两融/估值历史接入因子引擎、`12792d6`
补 2026-10-07 休市日 + 同日去重 + 新因子定权）。两边真重合**仅 CHANGELOG.md**
（不同区段，自动合并成功），代码零冲突。

### 审查要点（是否影响我方口径/基线）

- 新增 5 因子（`EXPECT_PEG`/`EXPECT_REVISION`/`MARGIN_NET_BUY`/`MARGIN_BAL_RATIO`/
  `PE_PCTL`）**权重 0**（待数据积累）；`FactorEngine` 改动为纯增量（新增可选参数
  与新数据源），既有因子算法未动 → 存量因子值不变。
- `DataDep.sparse()` + `Factor.sparseSource()`：稀疏源（逐日采集/打板/实时）跳过
  回测实时补算——与本地可复现性修复同向；`ScoringSignalProvider` 的"逐日期独立
  判定"逻辑保持不变（未被回退）。
- `TradingCalendar` 补 2026-10-07 休市日——在本次复验窗口之外。

### 合并后重算与复验（后端已换合并后代码）

因子预计算 2021-01-01 → 2026-10-16（约 20 分钟）+ 技术指标（约 4 分钟）后，
5 窗口结果与合并前**逐项相同**，说明合并未扰动基线：

| 窗口 | 收益 | 夏普 | 最大回撤 | 交易 |
|------|------|------|---------|------|
| 2022Q4 | +10.21% | 1.36 | 8.74% | 2 |
| 2023 | +8.31% | 0.45 | 14.95% | 5 |
| 2024 | +29.29% | 1.01 | 23.69% | 12 |
| 2025 | +20.60% | 0.82 | 14.39% | 8 |
| 2026 | +9.05% | 0.44 | 32.06% | 12 |

注：合并后单窗口回测耗时上升（>240s，此前约 60-120s）——新数据源（一致预期/
两融/估值缓存）的加载开销，属可接受成本，如需可后续加缓存/跳过。

---

## 复权口径修复合并 + 收敛校验；以及"窗口指标 ≠ 连续运行"的重要发现（2026-10-16）

### 合并对端的独立修复（`9572da1`）

对端 `c8fe54c` 与本地 `3542331` 是同一问题的独立修复，取舍后**采用对端实现为基础**
（更彻底）：`SinaAdjFactorClient.parse()` 遇非 qfq 载荷抛 IOException（区分"合法空
响应"）、重推"东财有分红但幅度源无数据"记 skipped 且不写盘、闸门拦下保持原状不写盘、
`backfillAdjFactor` 把 -1/3/4 冒泡为阶段错误、`Stats` 增 skipped/fallback。

本地补回：
- 回归测试 7 项——`AdjFactorBuilderTest` +3（健康合并判可信 / 闸门拦下判不可信且给
  东财退路 / 幅度源为空与纯东财等价、由调用方处置）；新增 `SinaAdjFactorClientTest` +4
  （非 qfq 载荷必抛异常 / 合法空响应返空 / HTTP 非 200 抛异常 / 倒序翻转 + f≤0 过滤）。
- 退化率聚合告警：skipped+fallback 占比 >20% 时 ERROR（逐股告警会被淹没，且
  `changed>0` 时 `noChange()` 分支不触发，中间态需要比例兜底）。

职责分工明确化：**builder 只负责"算得对不对"，"该不该写盘"由调用方判定**；
三处写入方（实时适配器 / `DataBackfillService.refreshFactors` / `backfillAdjFactor`）
全部走 `AdjFactorBuilder` 同一合并推导。

### 全市场收敛校验（并行 16 线程，110 秒/遍）

| 遍次 | scanned | changed | unchanged | noData | skipped | fallback | failed |
|------|---------|---------|-----------|--------|---------|----------|--------|
| 第 1 遍 | 5532 | **7** | 5438 | 76 | 1 | 10 | 0 |
| 第 2 遍 | 5532 | **0** | **5445** | 76 | 1 | 10 | 0 |

第 1 遍的 7 只差异来自**数据源抖动**（首次重推时这些股幅度源恰好为空、按当时的策略
写入了东财单源内容；本次取到完整幅度源 → 合并口径覆盖）。第 2 遍 `changed=0` ——
**磁盘与代码口径完全一致**。校验后按新口径重跑因子 + 技术指标（7 只股票的行已刷新），
窗口结果不变。

退化清单 11 只（可见、非静默）：闸门拦下 10 只（`000789` `000887` `000911` `600052`
`600092` `600381` `600664` `600752` `600883` `600884`）、幅度源无数据 1 只（`689009`
CDR）。抽验根因：这些股票的新浪序列存在**向上断点**（如 600381 在 2014 年 f 从
0.124 跳到 1.0、000887 在 2007-03-30 倍率 0.327），且多为退市/重组老股；
其中 4 只（000911/600092/600381/600752）**本无因子文件**，按"保持原状"策略不写盘。

### ⚠️ 重要发现：五窗口 5/5 ≠ 连续运行结果（aigu）

> ⚠️ 2026-10-19 更新：本节的 5 窗口/连续运行数字产生于**含污染 K 线**的数据。修复后重跑：
> **4/5 窗口盈利**（2026 为 −8.88%）、**连续 +25.39% 跑赢基准 +18.53%**（夏普 0.27）。
> "窗口制指标系统性偏乐观"这一**机制结论仍然成立**（差异来自空仓起步可选当期最强形态股），
> 但"连续跑输买入持有"已被修复轮推翻。具体数字以顶部 2026-10-19 节为准。

同一份代码、同一份数据，aigu 的两个口径差一个数量级：

| 口径 | 结果 | 说明 |
|------|------|------|
| 5 窗口独立跑（各以 100 万空仓起步） | **5/5 全盈利** | +10.21 / +8.31 / +29.29 / +20.60 / +9.05（链式 ≈ +103%） |
| 连续运行 2022-10-01 → 2026-10-16 | **+11.39% / 夏普 0.11 / 回撤 34.3%** | 基准 **+17.96%** —— 跑输买入持有 |

**证据链**（两者差异不是引擎问题）：
- 连续运行 2022-12-30 净值 1.1021，与 2022Q4 单窗口 **+10.21% 完全一致**——同起点同结果；
- 分歧出现在持仓延续之后：连续运行 2023 段 **-12.9%**（单跑 2023 窗口 **+8.31%**）、
  2024 段 **-7.8%**（单跑 **+29.29%**）；
- 机制：4 个槽位被**长持亏损仓占死**——威高骨科 -30.1%（持 268 天）、古井贡酒 -39.2%、
  振邦智能 -33.6%、三德科技 -39.1%（持有 400~585 天），年换手仅 6~8 笔；
  而空仓起步的窗口可以直接买当期最强形态股 → **窗口制指标系统性偏乐观**。
- 交叉验证环境可信：momentum 同区间 **+63.42%**（文档基线 +66.85%），同一台机、同一数据。

**对既有结论的修正**：CHANGELOG 里 aigu「完整周期 +67.86%」与 AGENTS.md「全程 +44.74%」
是**可复现性修复前**的数字，当前不可复现（对端自己的口径切换前重跑也是 +4.87%）。
5/5 窗口结论仍可复现（本轮四份窗口数字与切换前逐项相同，基准已列在下方）。

**建议**：以**连续运行**作为主指标重调退出逻辑。此前"无硬止损（hardStop=false）/无时间
止损"的结论是在窗口制指标上得出的——而连续口径下恰恰是长持亏损仓拖垮复利。
历史 `+67.86%` 那版很可能带着更紧的退出（时间止损等），后来因窗口指标变差被移除。

### 本轮最终验证数字（合并后代码 + 对齐口径 + 重算因子）

| 窗口 | 收益 | 夏普 | 最大回撤 | 交易 | 胜率 | 基准 |
|------|------|------|---------|------|------|------|
| 2022Q4 | +10.21% | 1.36 | 8.74% | 2 | 100% | +2.63% |
| 2023 | +8.31% | 0.45 | 14.95% | 5 | 100% | -7.42% |
| 2024 | +29.29% | 1.01 | 23.69% | 12 | 66.7% | +5.46% |
| 2025 | +20.60% | 0.82 | 14.39% | 8 | 87.5% | +30.39% |
| 2026 | +9.05% | 0.44 | 32.06% | 12 | 66.7% | -0.88% |
| **连续 2022-10→2026-10** | **+11.39%** | **0.11** | **34.33%** | **34** | **55.9%** | **+17.96%** |

全量测试 337 项 0 失败（Data 127 / Quant 116 / Analyst 29 / App 65，跳过 2）。

---

## 复权因子口径真正落地：修复 + 全市场重推 + 因子重算（2026-10-16）

上一节的核验发现"声称的重推未落到数据上"。本轮把三个缺陷全部修掉，**重跑全市场
重推与因子预计算**，并在新口径上复验 5 窗口基线。

### 修复（`3542331`）

| 缺陷 | 修复 |
|------|------|
| 幅度源为空 → 静默退化为旧口径（跑完 0 异常 0 变化） | `AdjFactorBuilder.buildDetailed` 显式返回 `MergeResult(points, fallback, reason)`；`rebuildOne` 计 `degraded` 并 WARN，退化率 >20% 时 ERROR 告警；`build()` 保留为兼容入口 |
| 口径双写（实时采集 + 回填各自用旧口径覆盖写盘） | `TencentFqKLineAdapter.refreshFactors` 与 `DataBackfillService.refreshFactors` 均改为委托 `AdjFactorRebuildService.rebuildOne` —— **复权因子只有一条写入路径** |
| 健全性闸门退回旧口径无日志 | WARN 输出点数与单调性，且由 `MergeResult` 上报计数 |

配套：`AdjFactorStore.buildFromDividends` 标注为旧口径（保留作退路与对照）；
术语纠正（幅度源是新浪，腾讯 qfq 因负价格弃用）；`DataModule` 重复 import；
`DataBackfillService` 两个死字段清理。回归测试 +3（幅度源为空必标记退化 / 健康合并
不得误标 / 闸门拦截必须标记），`AdjFactorBuilderTest` 10 项全通过。

### 全市场重推结果（`POST /api/data/backfill?phases=adjfactor`，约 50 分钟）

```
扫描 5532 / 更新 3218 / 退化 7(0.13%) / 失败 0
复权因子文件 4978 → 5452 个（+474 只此前完全没有复权因子 → 其 K 线从未做除权调整）
变化点总数 37509 → 58820 (+57%)  ← 东财漏记、幅度源捕获的事件被补回
```

- 全量审计：5452 个文件**全部**单调不减且 ≤60 点（0 非单调 / 0 超限 / 0 解析失败）
- 抽样复验（真实代码 + 真实数据源重算，12 只）：**12/12 磁盘 == 合并口径**（含茅台
  29 点、五粮液 30 点、平安 39 点——重推前全部停在旧口径 14/14/24）
- 实时路径端到端验证：`POST /api/data/collect?code=600176` 后 `CN/600176.bin` 被
  live 改写（13:44→17:34），而复权因子文件 **md5/mtime 完全未变**——旧代码此处会
  重写回 14 点旧口径

### 因子重算 + 基线复验（新口径）

`POST /api/precompute/factor` + `/api/precompute/tech`，2021-01-01 → 2026-10-16
（各约 17 分钟，709 万行）。评分磁盘缓存为空且版本含数据指纹，无污染。

| 窗口 | 旧口径 | **新口径** | 交易 |
|------|--------|-----------|------|
| 2022Q4 | +10.21% / 1.36 | **+10.21% / 1.36** | 2 |
| 2023 | +8.36% / 0.46 | **+8.31% / 0.45** | 5 |
| 2024 | +29.30% / 1.01 | **+29.29% / 1.01** | 12 |
| 2025 | +20.63% / 0.82 | **+20.60% / 0.82** | 8 |
| 2026 | +9.07% / 0.44 | **+9.05% / 0.44** | 12 |

**5/5 依然全部盈利**，各项差异 ≤0.05pp——口径修正是"更准"而非"更赚"，说明基线
不是旧口径偏差的产物。跨口径数字不可直接对比（见 AGENTS.md），此处仅作稳健性核对。

### 遗留项（0.13%，已可见、无需紧急处理）

7 只退化为单源口径（仍写盘，但口径等于旧东财推导）：`600664` `600884` `000789`
`600883` `600052` `000887`（健全性闸门：新浪序列存在"向上断点"——600664 在
2001-07-31 倍率 0.991、000887 在 2007-03-30 倍率 0.327，属上游序列口径断点/噪声）；
`689009`（CDR，新浪无覆盖，幅度源为空）。

**关键性质**：区间倍率 <1 的"向上断点"只要参与合并必然使累计因子非单调 → 必然触发
闸门 → 必然上报，**不存在静默写入坏序列的路径**。这 6 只股票的旧口径影响有限：其
断点均在 2016 年前，而前复权以最新日为锚，窗口外事件在窗口内近似抵消。

---

## 复权因子"静默无效"三层缺陷修复 + 合并口径真正落盘（2026-10-16）

上一节核验发现：全市场重推看似成功（5532/5532、0 异常），磁盘却仍是纯东财口径。
本次修掉三层成因，并**真正把合并口径写到数据上**（`AdjFactorBuilder`：东财事件全集 ×
新浪 qfq 区间倍率）。

### 修复清单

| # | 缺陷（核验报告编号） | 修复 |
|---|--------------------|------|
| 1 | `SinaAdjFactorClient.parse()` 响应异常时返回空列表（仅 WARN）→ 合并缺幅度依据 → 退化为纯东财 → 与磁盘同内容 → `samePoints` 判"无变化" → 不写盘、不计异常 | 非 qfq.js 载荷**抛 IOException**（合法空响应 `{"total":0,"data":[]}` 仍返空列表）；重推遇"东财有分红、幅度源无数据"记 `skipped` 并**不写盘** |
| 2 | 实时采集路径 `TencentFqKLineAdapter.refreshFactors` 仍走旧口径 `AdjFactorStore.buildFromDividends`，每次抓 K 线 `save()` 覆盖 → 即使重推成功也会被静默回退 | 该路径改走同一 `AdjFactorBuilder`；幅度源不可用或闸门拦下时**不写盘**（保留现有因子）+ WARN |
| 3 | 健全性闸门"退回旧口径"静默，外部无法区分"合并成功"与"整体退回" | 新增 `AdjFactorBuilder.buildDetailed()` → `Result(points, mergedTrusted, note)`；生产路径一律**不写退路口径**；`:rebuild` 统计新增 `skipped/fallback`，`changed==0` 输出 WARN |
| 4 | 回填阶段忽略 `rebuildOne` 返回值 → "5532/5532、0 错误"可以对应"0 变化" | `backfillAdjFactor` 把 failed/skipped/fallback 冒泡为 phase 错误（连续 8 次触发阶段中止） |

附带清理：`DataModule` 重复 import `ValuationCache`；`AdjFactorBuilder` /
`AdjFactorRebuildService` 文档里"腾讯幅度"改为实际使用的"新浪 qfq"（`matchTencent`
→ `matchMagnitude`）；`AdjFactorStore.buildFromDividends` 文档标注为<b>旧口径退路</b>、
`AdjFactorStore.samePoints()` 提为共享工具（重推与实时路径共用）。

### 落盘验证（全市场重推，并发 6，206s）

```
updated=741 unchanged=4704 noData=76 skippedNoMagnitude=1 fallback=10 failed=0
```

- 抽样（与核验报告逐项对上）：茅台 14→29、五粮液 14→30、平安 24→39、兖矿 16→34 个变化点；
- 交叉验证器 60 只抽样对账：**修复前 2 处分歧（300723 偏 0.60%、688503 偏 1.37%）→ 修复后 0 处**；
- 11 只未落盘（现已被显式告警，不再静默）：10 只合并序列非单调（闸门拦下，保留原口径）、
  1 只（689009）幅度源无数据 —— 待人工复核；
- 只有 13% 的股票口径发生变化：多数个股东财派息金额与交易所口径一致，两法结果逐点相同。

### 口径变更后的基线（重推 → 重跑预计算 → 重跑回测）

复权口径变了 ⇒ 历史回测数字**不可与该节之前的任何数字对比**（AGENTS.md「跨数据口径不可比」）。
重跑（2022-10-01 → 2026-10-16，975 周期）：

| 策略 | 口径切换前 | 口径切换后 | 变化 |
|------|-----------|-----------|------|
| momentum | +66.85% / 夏普 0.53 / 回撤 -29.36% | +66.85% / 0.53 / -29.36% | 无（选股未踩到变动的 13% 股票） |
| value | +50.76% / 0.48 / -21.69% | +50.02% / 0.48 / -21.69% | -0.74pp |
| garp | +28.87% / 0.31 / -20.73% | +29.17% / 0.32 / -20.73% | +0.30pp |
| aigu | +4.87% / 0.07 / -32.66% | +5.05% / 0.07 / -32.66% | +0.18pp |

影响面符合预期：只有 13% 的个股口径变化，且前复权序列在最新点为 1.0（等比缩放），
故以"同期比值"为主的动量/形态因子几乎不受影响，价值类因子受微幅价格水平变化影响。

## 逐日采集数据源接入因子引擎（2026-10-16）

一致预期 / 两融 / 估值历史三路**逐日采集**缓存接入因子引擎（5 个新因子）；
同时修掉一个让回测在 2026-10-07 直接中断的交易日历缺口。
新因子**权重 0**（历史覆盖不足，定权结论见末节）。

### 新增因子（`FactorEngine.computeConsensus` / `computeValuationPercentile`）

| 因子 | 数据源 | 计算 | 归一化 | 语义 |
|------|--------|------|--------|------|
| `EXPECT_PEG` | 一致预期 | 次年预期PE ÷ 明年EPS增速(%) | `peg/3×100` | 越高越贵（与 `PEG` 同口径） |
| `EXPECT_REVISION` | 一致预期 | 同财年 EPS 预测 vs 20 日前变化率 | `(rev+5)/10×100` | 越高=上修越多 |
| `MARGIN_NET_BUY` | 两融 | 融资净买入 5 日累计(亿) | `(x+5)/10×100`（±5亿） | 越高=杠杆资金流入 |
| `MARGIN_BAL_RATIO` | 两融 | 融资余额 ÷ 流通市值(%) | `ratio/5×100` | 越高=杠杆越拥挤 |
| `PE_PCTL` | 估值历史 | PE-TTM 在自身历史窗口的分位 | 分位×100（≥120 样本） | 越高=相对自己越贵 |

前视防护：三路数据一律按 `date ≤ asOf` 截断取最新快照/记录；一致预期的 EPS 修正**按财年对齐**
（跨年比较会算成假的"上修"）；同日重复采集的 (date, fiscalYear) 行读取时去重
（否则"最近两财年"取到同一财年，增速恒 0，EXPECT_PEG 整体失效）。

### 回测补算跳过稀疏源（`Factor.DataDep.sparse()`）

`ScoringSignalProvider.ensureFactorsPresent` 的"H2 缺因子 → 实时补算"对打板/一致预期/两融/
估值/实时来源的因子**直接跳过**：这类源缺失是常态，补算既填不上（`compute` 仍返回
`has()==false`），又要按日期把全市场重算一遍（实测 ~7s/日期）。新因子若不跳过，
2022–2026 每个日期都会触发一次全市场重算。

### TradingCalendar：补 2026-10-07（回测中断修复）

2026 国庆连休旧表只写到 10-06，日历把 10-07 当交易日 → 回测走到该日取不到市场快照，
抛 `MarketDailyStore 未配置或缺少 2026-10-07 的快照数据` 并终止（指数 K 线显示
实际复市日为 10-08）。补上该假日后回测正常跑完；同日因子行不再重算（975 个交易日）。

### 定权：暂不启用（非零权重会稀释评分）

- 数据起点：一致预期 2026-10-09、两融 2026-08-13、估值分位 2024-09-18
  （≥120 样本门槛 ⇒ 约 2025-03 中旬起有效；对照实验取 2025-04 起）。
- `StockFactors.score()` 以 `Σ|w|` 为分母、缺失因子按中性 50 参与 → 在无数据的历史日期给非零权重
  只会把分数拉向 50（稀释），等于让未经回测验证的权重在长窗口里生效。
- 做法：`GarpStrategyDef` / `ValueStrategyDef` / `MomentumStrategyDef` 登记为 0（待激活），
  自检提示"覆盖不足"；待覆盖 ≥95% 回测窗口后再定权。

### 回测对照（2022-10-01 → 2026-10-16，975 周期）

生产权重（新因子 0 权重）：

| 策略 | 总收益 | 夏普 | 最大回撤 | 胜率 | 交易数 |
|------|--------|------|---------|------|-------|
| momentum | +66.85% | 0.53 | -29.36% | 50.3% | — |
| value | +50.76% | 0.48 | -21.69% | 62.5% | 16 |
| garp | +28.87% | 0.31 | -20.73% | 55.6% | — |
| aigu | +4.87% | 0.07 | -32.66% | 59.5% | — |

（跨数据口径的数字不可直接对比：复权因子先后在 2026-10-15、2026-10-16 两轮重推，
口径切换后的基线见上一节。）

PE_PCTL 实验（garp -0.05 / value -0.08）：

| 区间 | 策略 | PE_PCTL=0（生产） | PE_PCTL 启用 | 结论 |
|------|------|------------------|-------------|------|
| 全程 2022-10→2026-10 | value | +50.76% / 夏普 0.48 / 回撤 -21.69% | +63.17% / 0.59 / -16.29% | "看起来"大幅改善 |
| 全程 2022-10→2026-10 | garp | +28.87% / 0.31 / -20.73% | +62.39% / 0.64 / -14.83% | 同上 |
| **有效覆盖 2025-04→2026-10** | value | +42.66% / 夏普 1.11 | +42.54% / 1.11 | **中性** |
| **有效覆盖 2025-04→2026-10** | garp | +10.40% / 夏普 0.32 | +0.35% / -0.02 | **明显变差** |

**结论：不采纳非零权重。** 全程的"改善"来自 2025-03 之前 PE_PCTL 无数据时的评分稀释
（缺失按中性 50 参与、仍计入 Σ|w| → 仓位/选股被改写），把因子真实覆盖区间的对照拉出来看，
value 中性、garp 明显变差 —— 稀释带来的收益不是因子 alpha。

**激活条件**：任一新因子的历史覆盖 ≥95% 回测窗口后，用同窗口对照实验定权；
在此之前保持 0 权重（自检会提示覆盖不足）。
## 远端数据层增强合并与口径核验（2026-10-16）

快进合并远端 4 个提交（`47ce4f9` LLM HttpClient 半死连接修复 / `39b6365`+`0b7abe5`
复权因子双源合并重推 / `190bdc2` 估值历史采集），与本地艾古工作**零文件重合**，
无冲突。合并后 2023/2024 两窗口回测逐项复现（+8.36%/5 笔、+29.30%/12 笔），
**我方 5/5 基线不受影响**。

### 核验发现：声称的"全市场复权因子重推"未落到数据上

用真实代码 + 真实数据源在内存中重算（只读，不写盘）比对磁盘，15 只抽样中
**凡"合并口径 ≠ 旧东财口径"的样本（8/8，覆盖 15/16/17/18 点四个写入批次）
磁盘全部等于旧东财口径**：

| 样本 | 磁盘 | 合并口径重算 | 旧东财口径 |
|------|------|-------------|-----------|
| 600519 茅台 | 14 点 | 29 点 | 14 点 |
| 000858 五粮液 | 14 点 | 30 点 | 14 点 |
| 601318 中国平安 | 24 点 | 39 点 | 24 点 |
| 600478 | 3 点 | 10 点 | 3 点 |

提交声称"5532/5532 重推完成、0 异常""60 只抽样对账 0 分歧"，但重推后**无任何
文件为今日 mtime**，且本地验证器实测报出 2 处分歧（300723 偏 0.60%、
688503 偏 1.37%）。三个缺陷叠加造成"静默无效"：

1. **幅度源静默降级**：`SinaAdjFactorClient.parse()` 在响应体异常时返回空列表
   （仅 WARN）。`magnitude` 为空 → `AdjFactorBuilder` 退化为纯东财口径 →
   与磁盘同内容 → `samePoints` 判"无变化" → 不写盘、不计异常。全市场跑完
   可以 0 异常而 0 变化。
2. **口径双写不一致**（结构性，比 1 更严重）：实时采集路径
   `TencentFqKLineAdapter.refreshFactors` 仍用旧的 `AdjFactorStore.buildFromDividends`
   （纯东财），且**每次实时抓 K 线都会 `save()` 覆盖**。即便重推成功，后续
   任意一次实时采集都会把该股复权因子静默回退到旧口径。
3. 健全性闸门的"退回旧口径"是静默的，外部无法区分"合并成功"与"整体退回"。

结论：复权因子口径**实际仍是旧东财口径**（故我方基线仍可比），远端承诺的
口径升级尚未生效。修复方向：① 幅度源为空而分红非空时判为异常而非"无变化"；
② 实时路径改走同一合并推导（或至少不要用旧口径覆盖）；③ 重推结束输出
changed/unchanged/noData 明细，changed==0 时告警。附带小瑕疵：`DataModule`
重复 import `ValuationCache`（两行相同）；`AdjFactorRebuildService` javadoc 仍写
"腾讯幅度"而代码已改用新浪。

**→ 上述三点已全部修复，并完成全市场重推与因子重算，见上一节。**

---

## 艾古策略形态标准重建（2026-10-10）

艾古策略由"排名挑前 N"改为"艾古量价形态五条件合取"，**完整周期收益 +0.81% → +67.86%**。

### 核心变更（`AiguStrategy.matchesAiguPattern`）

| 条件 | 阈值 | 实测依据（4978 只，2026-09-28） |
|------|------|--------------------------|
| 综合分 `aiguScore` | ≥50（弱势区 55） | 单条件放过 58.6%；门 44 形同虚设（放过 86.6%） |
| 多头逆击 `counterStrike` | ≥50 | 仅 9.1% 通过，最强过滤器 |
| 无空头杀伤 `bearStrike` | ≤30 | 50=既无趋势也无出击 |
| 路线图位置 `roadmapStage` | 15-80 | 排除出货(0)/退潮(5)与主升末段 |
| 质量底线 `fundamentalScore` | ≥60 | 40 放过未盈利科创板小盘（2026 实证单笔亏 -29%~-77%） |

合取后 4978 只中仅 29 只（0.58%）通过；对 `holdCount≤4` 足够——凑不齐就不开仓，`PortfolioConstruction` 只从 `intent.buys` 建仓，自然空仓。

### 关键修正：熊市门槛不再降低

旧实现熊市区 `gate = Math.min(entryGate, 30)`，比常态 44**更宽松**——"降低门槛换更多试错"正是 2024-02 微盘股崩盘期开仓亏损的根因（恒银科技 -53.6%、川大智胜 -56.9%）。新实现弱势区门槛升至 55，与"形态派不管牛熊，无标的即空仓"一致。

### 验证（三区间全胜）

| 区间 | 旧策略 | 中间态（质量底线 40） | 终态（质量底线 60） |
|------|--------|-------------------|-------------------|
| 完整周期 2022-10~2026-09 | +0.81% | +32.55% | **+67.86%** |
| 2024-01~2026-09 | -1.50% | +6.30% | **+78.26%** |
| 2025-01~2026-09 | +42.69% | -8.10% | **+27.93%** |

夏普 0.00/0.01/0.82 → 0.64/0.91/0.57；最大回撤 28.86%/29.24%/22.52% → 29.53%/28.45%/29.16%。

### 已否决的改动（均有回测实证，避免重复试错）

- `scoreFloor` 40→45：+42.69% → +6.96%（截断主升浪）
- `BEAR_EXIT` 60→50：交易数 22→529 笔（反复"卖出→买入→止损"死循环）
- 放量不涨退出（量比≥1.5 且涨幅<1%）：+42.69% → +18.09%（震荡市误杀）
- `maxHolding=150` 时间止损：+42.69% → +17.25%（截断长期盈利仓）
- 无人区退出（≥250 天且阶段<40）：当前区间 no-op，保留为长周期安全网

### 仓位配置对照实验（完整周期 2022-10~2026-09，总仓位均设计为可比）

| 配置 | 总收益 | 夏普 | 最大回撤 | 交易数 | 累计贡献 |
|------|--------|------|---------|--------|---------|
| **4 仓 × 20%（采用）** | **+67.86%** | **0.64** | 29.53% | 41 | +75.1% |
| 3 仓 × 30%（集中） | +34.79% | 0.33 | 40.97% | 30 | +39.5% |
| 5 仓 × 16%（广度，总仓位仍 80%） | +32.42% | 0.34 | 32.47% | 49 | +43.6% |

**集中方向失败**（-33.07pp）：单只赢家贡献仅放大 1.17 倍（非理论 1.5 倍，受现金约束），
但 `holdCount` 4→3 漏掉 4 只爆发股——维宏股份 +11.6%、康缘药业 +9.7%、
新易盛 +9.7%、盐津铺子 +8.0%，合计 +39.0%，几乎精确解释 -35.6pp 差距；
拖累端反而放大（三德科技 -10.7%→-12.5%），槽位少使换股频率降 27%（41→30 笔），垃圾持仓拿更久。

**广度方向同样失败**（-35.44pp）：5 槽确实捞回了集中组漏掉的票（维宏/康缘/新易盛），
但单位权重稀释（16%/20%=0.8）使 TOP 赢家贡献缩水——大中矿业两笔合计
+28.3% → +17.9%。稀疏爆发股的贡献高度集中（大中矿业一只占总贡献 38%），
稀释头名的代价大于增加一个边际槽位的收益。

**结论**：该策略收益引擎是"以足够权重抓到多个稀疏爆发股"，不是单一下重注，
也不是单纯铺广度。4×20 同时满足两条件，是真局部最优；27.5% 闲置现金是
形态标准的必要机会成本，也是把回撤压在 29.53% 的原因，不是待修复的缺陷。

### 候选池扩容失败：扩池不是"多给选项"，而是"重排队列"（2026-10）

必要池（bearStrike≤30 + roadmapStage 15-80 + fund≥60）有 39 只，
当前形态标准只用上 11 只，"浪费"的 28 只看似可回收。加入路径B
横盘蓄势确认（`consolZone≥20`）后候选池 11→19 只（+73%），实测：

| 版本 | 候选池 | 总收益 | 累计贡献 | 交易股票数 |
|------|--------|--------|---------|-----------|
| 路径A 单一确认（采用） | 11 | **+67.86%** | +75.1% | 32 |
| A+B 双路径 | 19 | +28.17% | +34.5% | 27 |

**根因**：`ctx.ranked()` 按 aiguScore 降序，买入循环只取前 `targetCount×2`（=8）个
候选。路径B 的横盘蓄势股 aiguScore 高达 60-71（博杰股份 71、铂科新材 70、
深南电路 70），把 aigu 较低但已确认的路径A 股票挤出队列——大中矿业
（基线贡献 +31.6%，占总贡献 42%）在双路径后**完全消失**，交易股票数反而从 32 降到 27。

**结论**：槽位有限 + 排序选择下，扩容候选池会重排谁被选中。未确认的蓄势票
aigu 分高、排序靠前，会系统性顶掉已确认的突破票。要扩池必须先改选择机制
（如按确认强度而非 aiguScore 排序，或给路径A 优先级），否则单纯放宽条件必然负优化。

**顺带暴露的单名依赖**：大中矿业一只股票占总贡献 42%（+31.6%/+75.1%）。
剔除它策略约为 +36%。这是该策略的真实风险特征——稀疏爆发股的命中主导收益，
回测收益有相当部分来自少量单名爆发，不应把 +67.86% 当作可稳定复现的期望。

### 分周期稳定性验证（2026-10，评估方法由"总收益"改为"跨周期一致性"）

因策略带彩票性质（单名占总贡献 42%），**高总收益不等于最优**。改用分窗口
盈利一致性作为主指标，把形态门临时关闭（等价旧策略 aiguScore≥44 &
counterStrike≥40）做同窗口对照：

| 窗口 | 旧策略（无形态门） | 新策略（形态五条件） |
|------|------------------|-------------------|
| 2022Q4 熊市尾 | +5.49% / 夏普1.03 | **+10.21% / 夏普1.36** |
| 2023 震荡熊 | **-9.40%** / -0.43 | **+7.34%** / +0.40 |
| 2024 先跌后涨 | **-22.21%** / -0.87 | **+16.73%** / +0.64 |
| 2025 牛市 | +42.12% / 1.30 | +20.63% / +0.82 |
| 2026 前九月 | **-18.63%** / -1.13 | **+9.07%** / +0.44 |
| **盈利窗口** | **2 / 5** | **5 / 5** |

**结论**：形态门的价值不在抬高峰值，而在**把彩票压成稳定器**。旧策略的
完整周期 +0.81% 靠 2025 单年 +42.12% 抵消 -9.4%/-22.2%/-18.6% 三个亏损年，
纯属押注；新策略无一年超过 +21%，但也没有亏损年，5/5 全正。

代价：放弃了 2025 年的爆发（+42.12%→+20.63%），2026 年回撤 22%→32%。
这是"用峰值换确定性"的自觉取舍——对有彩票性质的策略，这是正确方向。

**方法论沉淀**：此后评估该策略一律以"分窗口盈利一致性 + 各窗口夏普是否为正"
为主指标，完整周期总收益仅作参考（会被单名与单年主导）。

### 放宽方向全面验证（稳态 H2，2026-10-15）

对形态五条件的每一项单独放宽，全部破坏 5/5 一致性：

| 变体 | 盈利窗口 | 收益带 | 判定 |
|------|---------|--------|------|
| **基线 fund60/cs50/bs30/rm15-80（采用）** | **5/5** | +7.34~+29.30 | ✅ |
| fund ≥ 55 | 1/5 | -6.93 ~ +6.54 | ❌ 稳定性崩坏 |
| counterStrike ≥ 45 | 4/5 | -2.33 ~ +47.34 | ❌ 2026 转负 |
| bearStrike ≤ 40 | 4/5 | -7.45 ~ +26.59 | ❌ 2022Q4 转负 |

两个"差一点"的变体都说明同一件事：放宽任一条件都能在某些窗口换来更高收益
（cs≥45 让 2024 达 +47.34%、bs≤40 让 2025/2026 达 +26.6%/+18.2%），
但必然以另一个窗口转负为代价。**五条件缺一不可，当前配置是稳健最优点，
不是收益最优点**——这是本轮验证的核心结论。

### 已发现的回测可重现性缺陷（2026-10-15 已修复）

`ScoringSignalProvider.ensureFactorsPresent` 在 H2 缺因子时实时补算并回写 H2。
首个回测跑的是"H2 旧值 + 实时补算值"混合态，后续回测读回写后的 H2 值，
导致同一参数结果不同：2024 窗口首跑 +16.73%（9 笔）→ 稳态 +29.30%（12 笔）。
连续两次稳态运行结果完全一致（+29.30%/12 笔），故上文对比均取稳态值，
但**首跑数据不可信**。建议：回测前强制校验因子完备性，缺失即报错而非静默补算。

**修复**（`ScoringSignalProvider`）：三层缺陷叠加——①补算结果 `upsertFactors`
回写 H2（污染持久状态）；②`attemptedThisRun`/`permanentlyMissing` 跨日期累积，
使同一回测内先处理的日期有补算值、后处理的日期没有，结果依赖日期处理顺序；
③`freshCopy()` 把上述状态传染给副本。现改为：**只补内存绝不落库、每个日期独立
判定无跨日期状态**，并附 Loud 警告指引跑旧 CLI 的 `precompute` 对齐。
验证：冷启动连跑两次结果逐项一致（2024 +29.30%/12笔、2023 +8.36%/5笔），
H2 回写次数归零。

修复后 5/5 基线（可重现，替代上方受污染的旧数）：
2022Q4 +10.21% / 2023 +8.36% / 2024 +29.30% / 2025 +20.63% / 2026 +9.07%。
上方对比表中 2023（+7.34%）为污染态旧值，结论（5/5 vs 2/5）不受影响。

## freeway 1.5.6 适配（2026-09-28）

- **版本号 1.5.5 → 1.5.6**：根 POM 的 `freeway-parent` parent 与 `freeway.version`（`freeway-commons/ioc/http/boot/flow/db` 经 `dependencyManagement` 统一继承，无残留）。
- **`AppConfig.keys()` 上报**：1.5.6 新增 `UnknownKeysHook`（启动期对无人读取的 `freeway.*` 键一次 WARN），键宇宙取自 `AppConfig.keys()`；`AgentConfigLoader` 实现该方法——标准级联（files/CLI/env）与三层地板（config.json / API key 补齐 / H2-CORS 内嵌默认值）键名并集。未上报会让整应用的未知键检查静默失效。新增 `AgentConfigLoaderTest.reportsDeclaredKeysForUnknownKeyCheck` 钉住。
- **其余破坏性变更零命中**：`ModuleNode` 移入 `ioc.internal`、`AppBuilder` 消融进 `FreewayApp`、`FreewayApp.run(String[])`/`Container.moduleTree()`/`HttpConfigKeys`/`DbConfigKeys` 删除——本仓均未使用；`AgentApp` 的 `FreewayApp.create(...).config(...).start()` 链在新 API 原样保留；db/http/log 配置键字面量未改名。
- **验证**：主+测试代码零改动编译通过；`AgentConfigLoaderTest` 4 例 + `MetricsCollectorTest` 5 例绿；一次性启动冒烟（`FreewayApp` + `DbModule` + `HttpModule` + 故意写错的 `freeway.db.urll`）确认启动成功且 hook 精确提示 `did you mean 'freeway.db.url'`（冒烟用例已删）。

## freeway 1.5.3-SNAPSHOT — flow v3 适配（2026-09-18）

- **marker 注册表迁出框架**：引擎侧 `markerIndex()/register(TaskComponent)/addInterceptor` 与 `@FlowMarker`、`!marker` 词汇在 1.5.3 删除（任务词汇表封闭：`@name`/`#graphId`/内联组件；引擎加载后不可变）。新增应用侧 handler 表 **`TaskGraphDriver`**（implements `FlowDriver` + 虚线程 executor，贡献为 `"default"` 驱动）——注册时机与动态性不变（轮数仍随 `DIAGNOSIS_DEBATE_ROUNDS/DIAGNOSIS_RISK_ROUNDS` 在 `GraphSetup.ensureReady()` 装配），重名注册从静默覆盖改为响亮拒绝。
- **图 `stock-diagnosis.json` 词汇迁移**：`version 2→3`，30 处 `!name` 任务 → `@name`；4 个并行节点显式声明 `join: "shared"`——1.5.3 默认 `merge`（分支写隔离 + 写写冲突检测），本图分析师/辩论分支在 `KEY.error` 等失败路径共享键，保行为优先；按 fork 逐项切 merge 列入后续项。
- **拦截器装配前移**：`DiagnosisInterceptor` 从运行期 `engine.addInterceptor` 改为 `AnalysisModule` bind 期贡献 `Extension<FlowInterceptor>`（v3 成链即冻结）。
- **删 `FlowContainer`/迟到注入死链**：`ContainerLateFlowDriver`（子类 + `analysis.flowcontainer` 钩子回注容器——旧图全 `!marker`，该 `@bean` 路径从未真正生效）与其 RuntimeHook 一并删除；确需容器解析时 1.5.3 的 `FlowDriverDefault` 构造器直收 `Container`，无适配缝。
- **拦截器运行时校验适配**：`task.isMarkerRef()/markerNames()` → `isComponentRef() + substring(1)`（多标记交集匹配删除，图内本为单名）。
- **版本号 0.1.3 → 0.1.5**：根 POM + 5 子模块、CLI `@Command(version)`、前端
  package.json/lock、文档版本头（`docs/deployment.md` 框架版本头同步 1.5.3-SNAPSHOT）。
- **验证**：1.5.3 核心 `mvn install`；jujin-agent 全量编译 + 303 测试绿（排除 `BaiduKLineClientTest`，其 403 风控为已记录外部问题）；`DiagnosisPipelineAssemblyTest` 真实容器走通 v3 装配（driver 覆盖、handler 表、图校验、契约校验）。

## v0.1.8 — 全面审计实施（2026-09-18）

按审计清单逐批修复（P0/P1 为主；全量 311 测试绿 + vue-tsc 干净，BaiduKLine 已知外部问题除外）：

- **P0 复权因子双实例**：`KlineStore` 改注入容器单例 `AdjFactorStore`——先读后写不再吐未复权价；撕裂半行只丢该行。新增 `AdjFactorStoreTest` 两例钉住。
- **调度器**：周日 `0`/`7` 修正（旧 `0 6 * * 0` 静默永不触发）；非法 cron 注册即抛（分钟/小时越界不再钳位）；任务体投虚拟线程（数小时 collect 不再头阻塞 17:00 batch）；`runNow` 非阻塞返回 `started`；`stop()` 有界 await。新增 `ScheduleManagerTest` 4 例。
- **限流统一**：`HttpExecutor` 每次尝试取令牌、规则后注册追加重建令牌桶；`EastMoneyRateLimiter` 删与网关叠乘的传输重试（最坏 6 发→各层管各层）、间隔按完成时刻起算、删未限流兜底 return；`SectorCollector.fetchHotConcepts` 从裸 `HttpURLConnection` 收编进限流器。
- **预计算并发**：`FactorPrecomputeService` 信号量双释放删除、`running` 三处 CAS；`TechPrecomputeService` writer 硬化（异常记录+有界 offer/join、死亡即整批报错）；`/api/precompute/tech` 补 409。
- **原子写**：新增 `AtomicFile`（temp+ATOMIC_MOVE+尽力 fsync）；watchlist/alert/backfill 进度/stock_info/adj 因子/AnalystCache/NodeDetailCache/MemoryFileIO/DiagnosisStoreV2 统一落盘方式；watchlist 损坏先备份 `.corrupt` 再回落默认（不再静默 reseed 演示票覆盖用户数据）、新增 `update` 单锁读改写；`StockInfoEnricher.persist` 加锁+失败 WARN；`LimitUpCache` 异步写自查重（pendingDates）。
- **失败通道**：`GraphSetup.ensureReady` 先验后注册且前移到启动钩子（失败不再以 "already registered" 永久掩盖真因）；`DataCollector` @Inject 补 EventBus（采集进度/指标事件从潜伏到工作）；backfill 熔断相位报 `stopped` 非 `done`；`ResearchManager` 工具失败不再谎报 "Unknown tool"；CompletenessGate 降级名单补 observer。
- **契约接线**：`PipelineContract.Mode` 从死代码变为配置键 `agent.pipeline.contract-mode`（boot 注入）；`DiagnosisFreshness` 增 `LOGIC_VERSION` 代际常量，并如实修正"prompt 变更自动失效"的过度承诺（需 bump）。
- **数字修正**：REL_MOMENTUM 基准腿窗口 121→120 与个股腿对齐；`industry = area()` → `industry()`；反思基准收益改 `queryIndex`（旧读个股路径恒 null，alpha≡原始收益）；`StrategyParams.defaultsFor` 用规范化插件 id；因子 JSON 写侧剔除 NaN/Inf 并 WARN 点名；SLF4J `{:.0f}` 伪占位、两处 `%.2f` 默认 Locale、`Inflater.end()` 入 finally、`StockInfoIndex` 加载 synchronized+空缓存可重试、`NodeDetailCache` 路径段净化、`SectorRSService` 缓存 COW 快照+空结果缓存、`TradingCalendar` javadoc 反语更正。
- **门控回归**：`/api/backtest/run` 入 LLM-free 名单、`/api/dag` 摘掉误门控；新增 `LlmGateTest` 双向表驱动（常驻不误伤、LLM 不漏网）。
- **前端**：ChatView markdown 先转义（XSS）、诊断终态解锁输入、卸载即关流；历史查询携带 style（旧恒查 value 桶）；通知补 `collect:failed`、重连指数退避；quotes 空列表不发请求、非 2xx 不把错误体塞数组；回测轮询连续失败中止、窗口动态近一年；设置页默认值接入消费方（M5 收尾）。
- **旧 CLI 契约**：`watchlist -a` 读-改-写（旧全量覆盖=清库）；`batchTotalScored` 改读 `GET /batch/status`（旧 POST /batch/run 会重跑全市场评分）；`report` 直收 text/html；`profile get/update` 对齐 `InvestorProfile` 真实字段（PUT 全量 JSON 读改写）；guidance 三命令改 body `userId`；新增 `sendJson` 通道。
- **工程杂项**：rounds 默认值收敛 `KEY.DEFAULT_*`；同键 `SymbolSpec` 类型统一 Integer；data 模块删除零使用的 `freeway-http` 依赖；根 POM 声明 `skipFrontend`；cli POM 去冗余自身版本 + shade 对齐；`.npmrc` 废键、根 `auto` 杂物；`backend.sh` pkill 收窄、`tui.sh` 用 `sort -V` 选 jar（防 0.1.10 字典序错选）、`backtest.sh` 硬编码日期改当天；CLAUDE.md 三处漂移（路径/1.5.3/`FreewayApp.create`）、README 审计快照死链、`HttpModule`/`LlmGateFilter` 的 1.5.1 惰性实例化注释、本文件 v0.1.3 标题层级与重复段清扫。

- **配置完全并轨**：market 快照库从 bind 期 `ConfigBootstrap` 手造链急切建池改为 DataModule 的 `MarketDatabase` lazy provider（首用建池、`freeway.db.*` 池/凭证走容器 `SymbolSource` 级联——config 文件 tier 从此对两库统一可见、随 shutdown 关闭，且消除预热连接与启动 compact 竞争）；`DbCompactHook` 阈值、`ScheduledTasks` 5 个 cron 改容器级联读取；AppModule 的 `pool()/intConfig()/durationConfig()/parseDuration` 与 4 个 bind 期 `SymbolSpec` 删除。`ConfigBootstrap` 收窄为仅 bootstrap（容器前）消费方，javadoc 写明边界。
- **HomeView 去重**：删除不可达的批量评分/策略回测内嵌卡片及其全部脚本（AppHeader 已有 /batch /backtest 导航，独立视图为唯一事实源）。

- **旧 CLI 整备（M4 结构项）**：37 个顶层命令按「诊股与报告 / 行情查询 / 自选与持仓 / 量化与回测 / 运维与系统」五组重排，`--help` 注册表与文件声明序对齐；root `run()`/`main()` 归位类首「Root 入口」；pc 共享 helpers 归入量化组尾；两块空洞大横幅（`Commands`/`NEW COMMANDS`）与零散小横幅换为五组统一横幅。行为零改动（311 测试绿 + 命令集逐名比对一致 + 冒烟通过）。

有意留观察：CLI 剩余体量（Fa 2282 行，五组已齐；单命令最大 backtest ~250 行仍内聚，无独立测试/消费方判据不外提）、幸存者偏差（需退市历史数据源，属功能）、Mootdx 服务器缓存。

---

## v0.1.3 — 诊股管线接线审计 + PM 决断纪律 + 策略全链路区分（2026-09-16）

- **键值接线全面审计与修复**（四表对照后逐项证真）:
  - 复活整体失效的 `PipelineContract` 运行时校验（`meta.task` 恒 null → `node.task().markerNames()`），上线即揪出真实破损并现场修复；告警面 63 → 2（均真阳性）
  - 消灭"哨兵洗白"通道：trader/plan/manager/assumptions/辩论/风险 的"LLM 返回成功但契约字段缺失"路径统一为**显式失败 + `error_*` 锚点**；`CompletenessGate` 期望集改由 `consumed("core:pm")` 派生（轮数硬编码消失），`DiagnosisCheckpoint` 僵尸整体删除
  - 死代码清理：`CAT_*` 六死键（改 `requireStore` 响亮失败）、38 个 prompt 死字段、reflection 字面量/私有 nv、`registeredMarkers` 双真值源、interceptor 静态 label/progress 表、辩论共识幻影机制
  - `mode` 白名单收口（medium 缓存指纹永失问题）+ 图死边删除；risk 契约短名前缀修正（每 full 12 条假缺失消失）；展示/动态键按图外消费事实豁免
- **LLM 输出可靠性**: fast 模型预算 4096→8192→**12288**（混合推理模型 reasoning 吃满顶格致正文截断，实测复现）；`PromptRules` 共用输出纪律接入全部 15+ 提示词（JSON 单对象/禁 ASCII 双引号/长度上限）；工具多轮终态要求"只回 JSON" + `reply` 回退链（散文真内容不再丢弃）
- **PM 决断纪律**（消除和稀泥输出）: 先定方向立场、**默认方向=中立裁判 netTilt**（偏离须点名证据）、HOLD 为需辩护的主动决策（必须给出触发价+事件+复评时点的翻转条件）、BUY/OVERWEIGHT↔仓位>0 一致性（`PmDecider` 代码护栏降级 hedging）、confidence 50-65 禁作默认安全区、禁"观望/谨慎"虚词。实测：同票 reasoning 从"等待观察"变为「方向：中性偏空 …翻转条件：量比≥1.5 站稳 MA10…跌破 50.65 弱势确认」
- **策略全链路区分**: 分析师/辩论/风险/中立裁判注入流派导语与评判标准（此前仅决策侧感知风格）；plan/pm 框架段**补齐 quant**（措辞从 QUANT 档案直译）；`AnalystCache` 键加风格维度——修复"当日跨流派复用首派分析师输出"的口径污染（实测 300750 双派技术面结论相反：左侧分批 vs 不接飞刀）
- **诊股报告改版**: `ReportGenerator` 现代版式（决策横幅+置信/仓位条、九节卡片、LLM 文本结构化渲染、失败哨兵红色警示块、打印适配）；`/report` 端点直读落盘文件（旧实现每次全量重跑诊断）；前端下载按钮改为独立 HTML（非 CN/失败回退 markdown）
- **版本号 0.1.2 → 0.1.3**: 根 POM + 5 子模块、CLI `@Command(version)`、前端 package.json/lock、文档版本头
- **已知外部问题**: `BaiduKLineClientTest` 因百度接口 `403 hit risk`（上游风控）持续失败，与代码无关

---

## v0.1.2 — freeway 1.5.2-SNAPSHOT 升级 + 配置链重构（2026-09-15）

---

## v0.1.2 — freeway 1.5.2-SNAPSHOT 升级 + 配置链重构（2026-09-15）

- **freeway 依赖升级**: 父 POM `freeway-parent` 1.5.1 → **1.5.2-SNAPSHOT**、freeway 依赖同步（本地安装或 Central Snapshots）
- **配置链重构**（`ConfigLoader` SPI 与 `AppConfig.snapshot()` 被框架删除）: `AgentConfigLoader` 改为直接**实现 `AppConfig`**——委托 `ConfigLoaderImpl.load` 取框架级联（cli/sysprops/env/files），config.json(25)、API key 补齐(28)、内嵌默认值(30) 做成三个更低 `order()` 的 `SymbolProvider` 地板层；"完成仅填级联所缺"从命令式 putIfAbsent 合并改为 provider 链顺序的自然语义；热重载 watcher 归 standard 级联，地板层构造期快照
- **入口适配**: `FreewayApp.of` → `create`；config 改 eager 装配，`.args()` 死路径移除（args 由 `load()` 一次性消费）
- **flow 访问器 bare 化**: `Graph.getNodes→nodes`、`Node.getId/Title/Type→id/title/type`、`getMetaAsString→metaAsString`、`TaskDesc.getMarkerNames→markerNames`、`FlowDriverDefault.getContainer→container()`（`ContainerLateFlowDriver` 覆写点同步）、`toPlantuml→toPlantUml`
- **JSON 语义适配**（类型不符从静默 null 改为抛异常）: `config.json` 的 `flatten` 改用 `get(key) instanceof JsonObject` 判别，不再靠 `getObject` 吞 null
- **其余 API 收口**: `SymbolSpec.of` 描述参删除（5 处）、`JULFileHandler` 4 参便捷构造器删除（补 `flushIntervalMs=250`，2 处）、`ErrorHandlers.defaultHandler()` → `ErrorHandler.defaults()`、`PoolConfig` 12 位置参数 → `defaults().withX()` wither 链、`DEFAULT_HEALTH_CHECK_QUERY` 常量删除
- **日志文件名**: `freeway-log.properties` → **`freeway-logging.properties`**（1.5.2 起旧名不再被读取，仅启动提示）
- **一致性打磨**: 注释与实现同步（putIfAbsent/1.3.6-SNAPSHOT 等陈旧措辞清除）、版本口径（CLAUDE.md/docs）统一
- **版本号 0.1.1 → 0.1.2**: 根 POM + 5 子模块、旧 CLI 入口版本、前端 package.json/lock、文档版本头
- **已知外部问题**: `BaiduKLineClientTest` 因百度接口返回 `403 hit risk`（上游风控）失败，与升级无关，1.5.1 上同样复现

---

## v0.0.25 — freeway 1.5.0 升级 + 磁盘优化（2026-09-06）

- **freeway 依赖升级**: 父 POM `freeway-parent` 1.3.8 → **1.5.0**、freeway 依赖 1.3.8 → **1.5.0**（Central release）
- **API 适配**: `AppConfig.asMap()` → `AppConfig.snapshot()`（1.5.0 API 重命名）
- **H2 数据库压缩**: 手动执行 `SHUTDOWN COMPACT`，fundamentals 7.6GB → 2.2GB（-71%），market 505MB → 276MB（-45%），总计 **8.1GB → 2.5GB（节省 5.6GB）**
- **压缩阈值下调**: `agent.db.compact-threshold-mb` 默认 8192 → **4096**（4GB），更积极触发自动压缩
- **评分缓存自动清理**: 新增 `ScoringSignalProvider.cleanStaleCache()`，保存新缓存时自动清理旧版本和过期文件（默认保留 7 天），可配 `agent.cache.max-days`
- **缓存清理效果**: `outputs/batch/cache/` 从 11GB 清理至 0（9093 个缓存文件删除）
- **版本号 0.0.21 → 0.0.25**: 根 POM + 5 子模块、旧 CLI 入口版本、前端 package.json/lock、文档版本头

### freeway 1.5.0 主要变更
- **命名规则定稿**: `XDefault` vs `XImpl` 命名规则确立——外部可替换的默认实现定名 `XDefault`，其余定名 `XImpl`
- **freeway-cloud 安全增强**: CLASS 通道入站默认拒绝、hello-first 握手
- **SymbolSource 新增 `resolve(SymbolSpec)` 默认方法**: 向后兼容，取代两段式样板
- **包结构收紧**: 内部类型可见性变更，HTTP engine 21 个类型降 package-private

---

## v0.0.21 — 艾古量化因子接入 + CLI 流式优化（2026-08-25）

- **艾古观察员接入策略级量化因子**（cec4488）：新增 `AiguQuantFactorSource`（analyst 域接口）+ `QuantAiguFactorSource`（app 域实现）——诊断域与回测域语义打通，Observer 消费与 `AiguStrategy` 同源的因子快照
- **CLI 诊股流式输出全面优化 + 审计打磨**（84bd80e）：旧 CLI 入口 / `ApiClient.java` SSE 流式渲染重写，节点进度实时呈现
- **简化与一致性审计全修**（详见 `docs/audit-2026-08-25.md`）：LLM 门控单点化（恒注册 + `addLlm` 白名单断言）、~50 处手写错误响应收敛 `ApiException`、新增 `EnvCascade` 统一四级配置级联、调度任务体下沉 `ScheduledTasks`、默认值/常量去重、前端 localStorage 键收口、文档失真修正（README 适配器数/CLAUDE.md 降级链顺序等）

## v0.0.20 追加 — 数据源综合对比 + 字段级源组合（K 线 amount 东财补齐）（2026-08-21）

- **数据源对比结论（实证）**：K 线 OHLCV 腾讯（cred 9）最优——真实价不漂移、历史深；**腾讯/新浪均无成交额**，东财 push2his 是唯一真实 amount 源（volume 口径与腾讯完全一致 33472=33472）；公告三级互补（巨潮监管 + 财联社快讯 + 东财按股）；财务东财 datacenter 37 字段（+BS 合并）主力 + Infoway 估值补充
- **`EastMoneyKLineAmountClient`**（新增）：东财 push2his kline 拉真实成交额（fqt=0 不复权对齐真实价，分页 lmt=1000，失败返回空不阻断）
- **`KLineAmountEnricher`**（新增）：字段级合并器——K 线是数据结构，OHLCV 来自腾讯、amount 来自东财、复权因子来自东财分红；仅回填近期 120 天窗口（控制东财调用成本）；CDN 拦截时降级保留腾讯 VWAP 估算
- **链路接入**：`TencentFqKLineAdapter`（主采集）+ `DataBackfillService`（回填）写入前 enrich；周/月 K 聚合保留真实 amount 求和
- **实测**：东财 push2his 间歇 HTTP 000（CDN 封锁）时正确降级（600519 amount=4290976512 为估算值）；parse 单测覆盖东财行格式（amount 在 index 6）
- **测试**：`KLineAmountEnricherTest` 5 用例（secid 映射/近期回填/封锁降级/BarWithAmount 委托/parse 解析）

---

## v0.0.20 — 方案 A：真实价 + 复权因子表（K 线零重采）

- **架构**：`KlineStore` 改存**不复权真实价**（腾讯 day，永不漂移）；`AdjFactorStore`（`market/kline/adj/{code}.jsonl`）存标准累计复权因子变化点；读取时 `KlineStore.query` 按 `day(t)×C(t)/C(最新)` 转前复权（`queryRaw` 供真实价）。**新分红只需追加因子变化点，K 线零重采**（替代方案 C 漂移检测）
- **因子推导**：`EastMoneyDividendClient`（东财 RPT_SHAREBONUS_DET 分红送转记录）→ `f=P_pre×(1+S)/(P_pre-D)` 累乘（交易所除权参考价规则）。追加式：历史因子段稳定，新除权只追加
- **数据源对比（重大发现）**：腾讯 qfq 除权日收益失真 ~3%（600188 2023-07-17 真实 -8.67% 腾讯只显 -5.81%），累积全历史 17%——标准 A 股复权才是真实收益，旧基线（腾讯 qfq）value +205.55% 等虚高
- **全市场迁移**：5448 只 CN 日 K 重采为 day 真实价 + 4975 个因子表（`POST /api/data/collect?scope=all`，~45 分钟）；daily_chunk/因子重建
- **新基线（标准复权，真实收益）**：全程 value +60.99% / garp +38.34% / aigu -6.77% / momentum -17.86%；2025 段 value +66.81% / momentum +30.11% / aigu +24.23% / garp +17.66%
- **版本号 0.0.19 → 0.0.20**：根 POM + 5 子模块、旧 CLI 入口版本、前端 package.json/lock、文档版本头
- **测试**：`TencentFqKLineFactorTest`（真实价除权缺口 + 标准因子重建无缺口/最新价匹配）

---

## v0.0.19 — 复权基准时效检测（方案 C）

- **`AdjustmentDriftDetector`**（data/db 新增）：前复权数据相邻交易日跳空超板上限（主板 10%/双创 20% + 1% 余量，排除停牌复牌/次新股 <60 交易日）→ 判定该股复权基准失效（旧基准历史 + 新除权价混编）
- **`DataCollector.collectDrifted()`**：检测失效股 → 定向重采腾讯前复权（全市场 5534 只检测仅 ~370ms），避免每次分红后盲目全量重采
- **调度**：每日 15:30 `collect` 任务接入 `collectDrifted`；新增 `weekly-collect`（默认周六 14:00，`agent.scheduler.weekly-collect`）定期全量重采 + 因子全量重算兜底（漏报的小比例分红）
- **测试**：`AdjustmentDriftDetectorTest` 5 用例（正常序列/除权缺口/停牌容忍/双创 20%/主板 10%）；真实数据全市场检测 0 误报
- **版本号 0.0.18 → 0.0.19**：根 POM + 5 子模块、旧 CLI 入口版本、前端 package.json/lock、文档版本头

---

## v0.0.18 — freeway 1.3.8 正式版 + 版本号统一 + K 线前复权数据修复

- **freeway 依赖切正式版**: 父 POM `freeway-parent` 1.3.7-SNAPSHOT → **1.3.8**、freeway 依赖 1.3.8-SNAPSHOT → **1.3.8**（Central release，依赖树验证无 SNAPSHOT 残留）
- **版本号统一 0.0.17 → 0.0.18**: 根 POM + 5 子模块、旧 CLI 入口版本、前端 package.json/lock
- 文档版本头同步（CLAUDE.md / STORAGE.md / tui.md / strategy-design.md）

### K 线前复权数据修复（2026-08-20 晚，重大）
- **根因**：K 线数据混编前/后复权口径——TickFlow/Mootdx 返回不复权原始价（除权日跳空），backfill 的 mootdx 深拉直接覆盖 KlineStore，历史采集源（百度等）又混入后复权序列，导致除权股（科思/兖矿等）回测出现虚假收益（基线 aigu +156.09% 作废）
- **修复**：新增 `TencentFqKLineClient`（腾讯 `fqkline?fq=qfq` 前复权，分页至 2015）+ `TencentFqKLineAdapter`（CN 日/周/月 K **唯一持久化源**，周/月由前复权日 K 聚合）；TickFlow/Mootdx 停写 CN K 线；`DataBackfillService` 深拉改腾讯前复权优先
- **全市场重采**：5389 只 CN 日 K 前复权覆盖（`POST /api/data/collect?scope=all`，~13 分钟）；因子 + daily_chunk 重建
- **value 负收益两度失真修复**：① 退市股误选——`DefaultFilter.isStStock` 识别"退"但 `isTradeable` 只查 ST 前缀不一致，且 `ScoringSignalProvider` 对 `meta==null` 放行，退市股（退市观典 -77.7% 等）被 value 当"极度低估"抄底 → 评分预过滤 meta==null 时用股票名兜底拦截；② amount=0 致流动性误杀——腾讯 fqkline 仅返 OHLCV 无成交额，`isLiquid`（>1000万）把全市场几乎全过滤（评分池只剩 1-2 只）→ 客户端 `amount()` 用 `volume×100×VWAP` 估算（volume 为手，须 ×100）。修复后 value 全程 -5.62%→+205.55%
- **新基线（腾讯前复权 + 退市过滤 + amount 修正后）**：全程 value +205.55% / garp +44.23% / aigu +15.88% / momentum -12.11%；2025 段 aigu +89.35% / value +68.83% / garp +21.59% / momentum +19.12%

---

## v0.0.17 — 数据层优化 + 择时门控 + aigu 退出重构 + 脚本收编 bin/

### 数据层（8 项优化）
- **stock_daily_meta 写入停用**：采集链改走 daily_chunk，主库 `stock_daily_meta` 遗留空表（可 DROP）
- **AnnouncementsCache / 诊股 PE-PB 当日缓存**：同日重复请求不再 live fetch，回测/历史模式（asOfDate）由 `TopicCache.isFresh` 判定缓存可用（防未来数据泄漏）
- **当日评分复用预计算**：评分缓存 `outputs/batch/cache` 当日直接复用，批量评分/TOP10 秒回
- 快照库 `market.mv.db` 保留 `market_context`（0 行遗留）；主库 4 表 + 2 遗留空表

### 回测与策略
- **择时门控 `TimingGate`**：新仓按 timingScore 分级拦截（<45 全拦 / 45-60 缩仓25% / 60-75 缩仓50% / ≥75 放行），卖出永不拦截；**value/aigu 豁免**——momentum -6.02%→+5.13%、garp +71.70%→+124.34%（全程）
- **aigu 移除 TIME_STOP**：艾古有自己的退出时机判断（路线图出货/AIGU 反转/换股审视，平均持股 ~200 天）——全程 -3.07%→+21.97%；硬止损实验（15%/30%）负优化回退 `hardStop=false`
- **wavePosition 因子修复**：红5末升段（raw 75-90）线性降 100→40（原误 clamp 满分，药明康德案例）；牛市放宽 `bullRelax`=0（基准 000905 120日动量>15% 时不降分）——当时 aigu 全程 +156.09%（夏普 0.59）/ 2025 段 +19.48% [**注**：该数字基于混编复权口径的虚假数据，v0.0.18 已修复为腾讯前复权，见下]
- **chaseFilter 追高拦截**：近 5 日涨幅>25% 拦截，机制+测试保留，实测负优化默认关闭（=0）
- 历史因子全量重算走 `POST /api/precompute/factor`（MERGE 幂等，2022-10→2026-08 约 3.5-4 分钟）

### 脚本与工具
- 运维脚本收编 `bin/`：`jujin-agent.sh`/`.bat`（生产启停 + build/rebuild）、`backend.sh`（开发后端）、`backtest.sh`（回测运行器）、`precompute.sh`（因子重算）、`topscore.sh`（今日 TOP10）、`tui.sh`/`tui.bat`（TUI 启动器，target jar 优先 + 端口健康回退 8080）
- `agent.sh` 并入 `jujin-agent.sh` 删除；`tui.sh`/`tui.bat`/`jujin-agent.sh` 移入 `bin/`

### 基线
- **回测基线（2026-08-20，历史因子 2022-10→2026-08 重算）**：aigu +156.09% / value +131.50% / garp +76.10% / momentum +4.84%（全程）；2025 段 aigu +19.48% / garp +32.60% / value +15.50% / momentum +14.32% [**作废**：混编复权口径虚假数据，新基线见 v0.0.18]

---

## v0.0.15 — 数据层确定性 + 相对强度因子 + 回测可复现性

### 因子与策略
- **REL_MOMENTUM 相对强度因子**: 个股120日收益 − 市场(000905)120日收益，momentum 策略换用（MOMENTUM→REL_MOMENTUM 0.31）——消除绝对动量虚高与逆势追高，**momentum 回测 -0.9% → +34.5%**
- **SectorHeatService 快照冻结**: 预计算期间锁定板块快照，批次内因子严格确定
- **评分缓存指纹失效**: 板块快照/新闻/资金流变化 → 评分缓存自动失效（SHA-256 指纹入文件名）；`loadFromDisk` 精确版本匹配（修复 prefix 匹配导致版本失效机制失效的缺陷）
- **FactorIcAudit 单因子 IC 审计工具**: 19 截面逐因子分层收益（top10%−bottom10% 未来20日），ROADMAP IC 最优（+0.0073）
- 动量策略过热/转弱/横盘闸门机制（实验验证后默认关闭，entryGate(ctx) 保留）

### 数据层正确性/性能
- **KlineStore 写路径重构**: 尾部追加（O(new)）+ 每文件双锁（JVM+FileChannel）+ 拒绝覆盖未知格式
- **TopicDataResolver K线新鲜度** 用 latestDate 判定（日3/周10/月45天；回测模式只验覆盖度防未来数据泄漏）
- **DataFeed.collect** 并行等待 + 统一 35s deadline + 超时取消虚拟线程；`Mode` 枚举语义收敛（MERGE/FIRST_HIT）
- **TopicCache SPI 注册化**（取代 TopicDataResolver 手工 switch 分发）；daily_chunk **SnapshotMatrix 并行数组** + 回测预热
- searchCache 风格 TTL 生效（momentum 10/quant 8/garp 20/value 30min）；liveCache 短 TTL（回测禁用）
- TopicNormalizer 源过滤 + 周/月K线 label + 多源一致性日志；JsonlCacheBase 大小滚动

### HTTP 统一
- **HttpExecutor**: 读超时补丁 + 按源令牌桶限流 + 指数退避重试 + 状态码重试；SourceRules 按源配置（gtimg/sinajs/eastmoney/yahoo/tickflow）
- 12 个 client 迁移统一执行器；WebhookClient/DefaultHttpGateway 收敛；`http.connectTimeoutSec` 配置键移除（连接池由 DataUtils.HTTP 接管）

### 回测与修复
- **预计算锁残留修复**: `precomputeIncremental` 嵌套调用必抛 + 无 finally 复位 → `precomputeAllStockFactorsInternal` 拆分 + `releaseRunningLock` 统一释放
- **基准指数重采**: IndexKlineReimport 全量 6 指数到 index 子目录（根目录损坏文件备份 .legacy.bak）+ KlineMarketDataAccess 根目录回退——修复 benchmarkNav 恒 1.0 缺陷
- 版本升级: **freeway 1.3.7 → 1.3.8**（ErrorHandler 替代 ExceptionMapper，H2 30s 断流修复）；**H2 2.3.232 → 2.4.240**；版本 **0.0.13 → 0.0.15**

### 回测基线（2025-01 → 2026-08，修复后）
aigu +108.4%（超额+65.4pp）| momentum +34.5% | garp +18.5% | value +13.5%——同一因子表多次回测结果严格一致

---

## v0.0.13 — 预计算多库 + DAG 扩展 + aigu 策略

### 存储/回测
- **多 H2 库拆分**: `store/precomputed.mv.db`（precomputed_factors + tech_indicators）+ 新增 `store/market.mv.db`（daily_chunk 按日打包快照，回测热路径主源）
- `stock_daily_meta` / `market_context` 降级为只读回退，不再写入（迁移工具 `MarketDailyMigrator`）
- 预计算服务 `FactorPrecomputeService`：全市场 49 因子 + 技术指标，按日切片（~5500 只虚拟线程并发）
- 回测评分磁盘缓存上线（`scores-{date}-v{hash}.jsonl`，跨策略复用）

### 诊断引擎
- DAG 扩展至 **39 节点**（light 21 / full 39；medium 32 保留在图定义中）
- PM 决策升级为 **5 档**: BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL
- 分析师失败重试: AnalystFundamentals 3 次、其余 2 次

### 数据层
- 基本面存储迁入 H2: `store/fundamentals.mv.db` → `fin_data` 表（`FinDataStore`，取代旧逐股 JSONL 缓存）
- 新增适配器: `TickFlowKLineAdapter`（分笔聚合）、`VolumePriceFundFlowAdapter`（量价推算）、`DabanAdapter`（打板/涨停数据）
- `XueqiuSentimentAdapter` 移除（雪球公开 API 永久关闭）

### 策略/CLI
- 新增 **aigu（艾古）策略**（AiguStrategy + AiguStrategyDef），共 4 种策略
- CLI 新增 pc-* 预计算系列（pc-factor/pc-tech/pc-ready/pc-status/pc-reset）、score、scheduler 等子命令（共 39 个）

---

## v0.0.12 — 目录重构 + 文档中文化 + 版本规范

### 目录重构
- **五层生命周期分层**替代旧平铺布局：`config.json`(根)/`market/`/`store/`/`runtime/`/`outputs/`/`logs/`
- `cache/` → `market/`，`state/` + `config/` → `store/`，`db/` → `store/`（H2 并入），`run/` → `runtime/`
- 新增 `outputs/`（回测结果/批量评分/推荐）、`runtime/`（checkpoint/backfill/pid）
- `log/` → `logs/`，`config.json` 从 `config/config.json` 升至根目录
- **26 个文件**路径常量全部更新，`STORAGE.md` 全量重写（含分层说明 + 生命周期表 + 加载矩阵）

### 文档
- **全部 21 份文档统一中文**（CLAUDE.md、README.md、PIPELINE_PATTERNS.md 等全量翻译）
- **全量过时引用修复**：`freeway-agent` → `jujin-agent`，版本号 → v0.0.12，`config/config.json` → `config.json`
- CHANGELOG 新增 v0.0.11/v0.0.12 条目
- HANDOFF.md 全量重写

### 回测日志
- 统一回测日志器，每趟独立文件 `backtest-{strategy}-{timestamp}.log`
- BacktestEngine 完整建仓交易流程日志（启动头/每日明细/完成总结）

---

## v0.0.11 — 数据管线 + 回测日志 + 因子审计

### 数据采集管线
- **全市场采集**: `DataCollector` 从 watchlist-only 扩展到全市场三层体系
  - `collectWatchlist()` / `collectWatchlistIfStale(1)` — 自选股
  - `collectAll()` / `collectAllIfStale(1)` — 全市场 ~5500 只
- **限流**: 每只 200ms sleep 避免 API 封禁
- **调度**: 每日 15:30 自动全市场增量采集（skip fresh，只采陈旧）
- **进度日志**: 每 500 只输出进度条
- **ST 过滤**: `BatchScoreEngine` 自动跳过 ST/\*ST/退市股

### 回测日志
- 统一回测日志器 `com.jujin.agent.backtest`
- 每轮回测独立日志文件: `backtest-{strategy}-{timestamp}.log`
- `BacktestEngine` 输出完整建仓交易流程:
  - 启动头: 策略名、初始资金、基准、费率
  - 每日有交易时明细行 (NAV/现金/持仓)
  - 完成总结: 总收益/年化/Alpha/夏普/卡玛/最大回撤/胜率

### 因子审计
- 全链路前瞻偏差审计通过: K线截断、基本面 90 天延迟、技术指标滑动窗口均为 asOf 时点隔离

### 基础设施 (Session #1-2)
- 项目改名 freeway-agent → jujin-agent
- H2 数据库迁移 `~/.freeway-agent/` → `~/.jujin-agent/`
- 调度器 2 个新任务: `collect-all`(手动) + `collect`(15:30 全市场)
- `scheduler.log` 独立日志（`attachSchedulerHandler` 手工 attach）
- Daemon 脚本 `bin/agent.sh`

---

## v0.0.7 — 多周期月线 + DeepSeek 合规 + 管线深化

### 月线多周期
- `TechnicalSummary.computeMonthly()` + `MonthlySummary` record（趋势/MA3-MA6排列/方向共振）
- `MarketAnalyst` 消费日线+周线+月线三周期，"daily vs weekly vs monthly"

### DeepSeek API 合规
- `buildBodyFinal()` 补 `response_format: json_object`（多轮 tool-calling 终态）
- `max_tokens` 实例化：fast=4096 / deep=8192 / thinking=8192
- PM 节点引入 Thinking Mode：`thinking: {type:"enabled"} + reasoning_effort: "high"`（非 `deepseek-reasoner` 独立模型）

### Plan 结构化字段接入
- `makePlan()` 解析 entry_range/stop_loss/target/horizon/catalysts/risk_reward 存 ctx
- `buildTraderInput()` 注入精确入场区间+止损价+目标价
- PM `buildFinalDecisionInput()` 注入计划持仓周期 vs 风格要求

### Manager 多轮深化 (deepenData)
- Manager 新增 `deepenData(topic)` tool：DataSession.extend() → 严格 Freshness 重查
- Manager prompt STEP 3 Contradiction Identification

### 分析师置信度 + 矛盾识别
- 7 分析师 JSON schema 新增 `llm_confidence`(0-100)
- `NodeOutput.put/confidence()` 读写 + `AnalystReport.confidence` 字段
- Manager prompt STEP 3 显式识别分析师矛盾，`llm_conflicts` 注入 BullBearDebate

### 诊股缓存
- `DiagnosisFreshness` 变化指纹：SHA256(logic + data dates)
- `NewsCache/AnnouncementsCache/SectorCache.latestDate()`
- `DiagnosisStoreV2.findCached()`：同日+指纹匹配 → 直接返回

### KEY 审计 + 死代码清理
- 全量 KEY 读写一致性审计（40+ 键验证通过）
- 清理 14 个死常量（PLAN_*/TRADER_* 子字段 + CAT_MARKET + LLM_ROLE）
- `QUALITY_FAILURE_COUNT` 始终写入

---

## v0.0.6 — 规范审计 + 代码修复 + IoC 收敛

### Bug 修复

| # | 问题 | 修复 |
|---|------|------|
| B1 | Error key 前缀/后缀不匹配 | `BaseAnalyst`/`RiskDebate` 写 `node + "_error"`（后缀），`DiagnosisInterceptor` 读 `"error_" + node`（前缀）→ 7 分析师 + 风险辩论的 SSE 错误事件永不发射。新增 `KEY.error(node)` → `"error_" + node`，3 处改为 `ctx.put(KEY.error(…), …)` |
| B2 | `resolvePending` 投资风格静默失败 | `getPending(code)` 返回任意风格第一个 pending，`resolve()` 按 `activeStyle.id()` 查找 → 风格不匹配时 key 对不上直接 return。改为 `pending.investStyle()` |

### 架构完善

| # | 改动 | 说明 |
|---|------|------|
| A1 | PM 仓位硬约束双层防护 | Prompt 引导（LLM 指令）+ Code 安全帽（`finalDecide()` 读取 `maxPositionPct`，超限 clamp + WARN 日志） |
| A2 | 分析师层哲学独立性 | 删除 `FundamentalsAnalyst` 提示词中硬编码的 contrarian strategy 声明，恢复三层架构 |
| A3 | 反思提示注入分析师报告 | `generateReflection()` 新增 `e.reportsJson()` 传入 LLM，支持逐条验证 7 个分析师判断 |

### 命名规范化

| # | 改动 | 说明 |
|---|------|------|
| N1 | `valueContrarian` → `value` | 投资风格 canonical ID 简化，保留 `valueContrarian` 为向后兼容别名。全链路更新：后端 11 文件 + 前端 3 文件 + 文档 3 文件 |
| N2 | `StockNameIndex` → `StockInfoIndex` | 文档统一为实际类名 |

### IoC 收敛

| # | 改动 | 说明 |
|---|------|------|
| I1 | 消除 c-> lambda | `FastLlmClient`/`DeepLlmClient` 加 `@Inject` + `@Value` 构造器，`AnalysisModule` 从 `to(c -> new FastLlmClient(...))` 改为 `to(FastLlmClient.class)` |
| I2 | @Value 配置全量迁移 | `AGENT_INVEST_STYLE`（AnalyseGraph）、`LLM_API_KEY`/`LLM_BASE_URL`/`LLM_FAST_MODEL`/`LLM_DEEP_MODEL`/`LLM_BACKUP_URL`（LlmClient）全部改为 @Value 注入 |
| I3 | Config API 统一 | `DebateSummarizer`/`WebhookClient`/`InfowayClient` 的 `System.getProperty/env` 改为 `Config.isDiagnosisDebateCompress()` / `getNotifyWebhookUrl()` / `getInfowayApiKey()` |
| I4 | isLlmReady 简化 | `AnalysisModule`/`AppModule` 从 3 行 env var 检查简化为 `ConfigStore.resolveApiKey() != null` |

### 规范审计（7 份文档 vs 代码对比修正）

| 文档 | 主要修正 |
|------|---------|
| `STORAGE.md` | K线 big-endian（非 little-endian）、heap buffer（非 mmap）、V1 透明兼容（非迁移）、investStyle 字段补充、全量重写（非增量 upsert）、加载机制表扩展 |
| `ARCHITECTURE.md` | DAG 30→24 节点、QualityGate 位置（分析后非前）、新增 6 个 DAG 节点、adapter 15→19、endpoint 30+→60+ |
| `docs/DATA_ARCH.md` | K线格式三连修正、adapter 数量、DAG 节点数、SSE 事件格式、Manager 数据访问例外、checkpoint 状态 |
| `docs/DATA_SPEC.md` | credibility 值全量对齐、HotMoneyAnalyst SIGNALS（非 SENTIMENT）、MarketAnalyst 无 dataSpecs、fundamentals-cache 归位、K线格式 |
| `ROADMAP.md` | 多周期 K 线移到已完成、DAG 30 节点、重试范围修正、fallback 状态降级、7 项重复清理 |
| `PIPELINE_PATTERNS.md` | PM 双层约束描述、KEY.error() 方法补充、KEY 常量名更新 |
| `TODO.md` | 清理 7 项已完成重复、虚假完成修正、建议顺序精简 |

### 版本

| 变更 | 说明 |
|------|------|
| 0.0.4 → 0.0.5 | pom.xml ×3 + package.json ×2 + ROADMAP + STORAGE/DATA_ARCH/DATA_SPEC 文档版本号 |

---

---

## v0.0.1 — 初始架构 (2026-06-27)

### 设计改进 (D-series)

### 设计改进 (D-series)

| # | 改进 | 实现 |
|---|---|---|
| D1 | 共享 HttpClient | `DataUtils.HTTP` 全局复用，8+ 客户端共享连接池 |
| D2 | Token 感知 | `TokenCounter` 估算中文字符 token 数，超 64K 阈值自动截断新闻 |
| D3 | 重试机制 | `runAnalyst`/`runNewsAnalyst` 失败自动重试 1 次 |
| D4 | K线走数据库 | A股诊断从 `KLineRepository.query()` 读 K线，不再实时调百度 API |
| D5 | Watchlist 持久化 | `WatchlistStore` JSON 文件读写，`GET/POST /api/watchlist/{market}` |

### 新能力 (M-series)

| # | 能力 | 端点 |
|---|---|---|
| M1 | 回测系统 | `GET /api/backtest/{code}?from=&to=` — 历史诊断，胜率/收益率统计 |
| M2 | 多股票对比 | `GET /api/compare?codes=a,b,c` — 逐只诊断 + LLM 综合排序推荐 |
| M5 | PE 筛选器 | `PeScreener(PE<30)` 评分公式 `100 - PE×10` |
| P3 | 信号数据 | `SignalDataClient` — 龙虎榜/一致预期/概念板块 |

### 数据层整理 (前期)

| 改动 | 说明 |
|---|---|
| `StockQuote` → `GlobalQuote` 统一 | 删除死代码 StockQuote.java |
| `KLineBar` 公共接口 | 消除反射和 instanceof |
| `DataUtils` 集中常量/helper | GBK/UA/Pattern/field/bd/lng/intParam |
| `TencentQuoteClient` 三市场统一 | CN/US/HK 一个解析器 |
| `IndicatorService` 提取 | 从 GlobalQuoteModule 分离 |
| `DiagnosisMemory` Phase B | 回溯反思，cross-ticker 记忆 |
| 共享 HttpClient | `DataUtils.HTTP` |

### 管线完善 (前期)

| 改动 | 说明 |
|---|---|
| 24 节点 DAG | 7 Analysts → Quality Gate → 3 轮辩论 → Plan → Trader → 2 轮风险辩论 → PM |
| 5 档评级 | BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL |
| SSE 进度可视化 | 24 节点实时进度 + 摘要 + 点击展开 |
| Markdown 报告下载 | 前端生成 .md 文件，含全量分析 |
| EventBus 事件流 | `/api/events/stream` SSE 推送采集/诊股通知 |

---

## 新增 API 端点汇总

### 行情数据
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/quote/{code}` | A股实时行情 |
| GET | `/api/quotes/batch?codes=a,b` | A股批量行情 |
| GET | `/api/quote/{code}/kline?days=60` | A股日K线 |
| GET | `/api/screen` | 选股信号 (MA金叉) |
| GET | `/api/us/quote/{ticker}` | 美股行情 (Sina→Tencent) |
| GET | `/api/us/watchlist` | 美股自选列表 |
| GET | `/api/us/kline/{ticker}?num=120` | 美股日K线 |
| GET | `/api/us/indicator/{ticker}/{name}` | 美股技术指标 (macd/rsi/kdj/boll/ma) |
| GET | `/api/hk/quote/{code}` | 港股行情 (Tencent→Sina) |
| GET | `/api/hk/watchlist` | 港股自选列表 |
| GET | `/api/hk/kline/{code}?range=6mo` | 港股日K线 |
| GET | `/api/hk/indicator/{code}/{name}` | 港股技术指标 |

### 诊股
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/diagnosis/{code}` | A股诊股 (24 节点 DAG) |
| GET | `/api/diagnosis/{code}/stream` | A股诊股 SSE 进度流 |
| GET | `/api/us/diagnosis/{ticker}` | 美股诊股 |
| GET | `/api/us/diagnosis/{ticker}/stream` | 美股诊股 SSE |
| GET | `/api/hk/diagnosis/{code}` | 港股诊股 |
| GET | `/api/hk/diagnosis/{code}/stream` | 港股诊股 SSE |
| GET | `/api/diagnosis/health` | 诊股引擎状态 |

### 高级分析
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/compare?codes=a,b,c` | 多股票对比诊断 + 排序推荐 |
| GET | `/api/backtest/{code}?from=&to=` | 历史回测 (胜率/收益率) |
| GET | `/api/watchlist/{market}` | 读取自选列表 |
| POST | `/api/watchlist/{market}?stocks=a,b` | 保存自选列表 |

### 数据管理
| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/api/data/collect` | 触发K线数据采集 |
| GET | `/api/data/stats` | 数据库统计 |

### 事件与健康
| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/events/stream` | SSE 事件流 (采集/诊股通知) |
| GET | `/healthz` | 健康检查 |

---

## 配置项

| 变量 | 默认值 | 说明 |
|---|---|---|
| `LLM_API_KEY` | (必填) | API 密钥 (也支持 `DEEPSEEK_API_KEY`) |
| `LLM_BASE_URL` | `https://api.deepseek.com/v1` | API 端点 |
| `LLM_FAST_MODEL` | `deepseek-v4-flash` | 快速模型 (分析师/辩论) |
| `LLM_DEEP_MODEL` | `deepseek-v4-pro` | 深度模型 (Manager/PM) |
| `DIAGNOSIS_DEBATE_ROUNDS` | `3` | 牛熊辩论轮次 |
| `DIAGNOSIS_RISK_ROUNDS` | `2` | 风险辩论轮次 |
| `MEMORY_MAX_ENTRIES` | `50` | 记忆日志最大条数 |
## 账户/云改造 22：心法库走共享账户库（2026-11-13）

`PlaybookStore` 改用 `AccountDatabasePort`，cloud 走共享 Postgres 账户库；
新增 `cloud-account/V2__playbook.sql`。默认 `mvn verify` 1777 测试。

## 账户/云改造 21：剩余全局账户枚举收口（2026-11-13）

`ScheduledTasks` 账本回填、`DataRuntimeWiring` 自选预热改用 `AccountDirectoryPort`；
`MetricsInvalidationHandler` 只统计当前请求账户，不再跨账户聚合。默认 `mvn verify` 1776 测试。

## 账户/云改造 20：全局异步并发槽（2026-11-13）

新增 `AsyncSlotStore`（本地内存 / Postgres），`AsyncTurns` 先占全局 2 个并发槽再提交任务，
心跳续期、结束释放，避免多副本各自跑满 2 个任务。默认 `mvn verify` 1776 测试。

## 账户/云改造 19：PostgreSQL 连接配置收口（2026-11-12）

新增 `CloudPostgresConfig` 统一连接键；cloud 测试默认配置移到
`postgres-test.properties`，由 `PostgresTestSupport` 按 `JJ_TEST_POSTGRES_*` /
`JJ_CLOUD_POSTGRES_*` / 系统属性覆盖。默认 `mvn verify` 1775 测试。

## 账户/云改造 18：异步运行登记续期（2026-11-12）

`AsyncRunningStore` 增加 `touch`，`AsyncTurns` 为每个受理任务每 3 分钟续期，避免超过 10 分钟的
长任务被其他副本重复受理。cloud/DB 测试全部改为直连真实 PostgreSQL，删除 cloud 的 H2 依赖；
真实 PG 8/8 通过，默认 `mvn verify` 1775 测试（4 skip）。

## 账户/云改造 17：AsyncTurns 运行登记与队列上限跨副本（2026-11-12）

新增 `AsyncRunningStore`（本地/Postgres），异步提交的重复拒绝和运行计数跨副本共享；
队列状态增加 `queued`，offer/offerFront 用 CAS 原子检查上限。真实 PG 集成测试 8/8 通过，
默认 `mvn verify` 1779 测试。

## 账户/云改造 16：TurnQueue / SteerMailbox 跨副本（2026-11-12）

`TurnQueue`/`SteerMailbox` 抽出存储后端，cloud 使用 Postgres 逐项队列表与共享状态，
支持跨副本排队、暂停/恢复、插话投递；本地仍保留内存/Sink 实现。真实 PG 集成测试
7/7 通过；默认 `mvn verify` 1777 测试（PG 用例需 DSN）。

## 账户/云改造 15：运行时租约与审批跨副本（2026-11-12）

新增 `TurnLeaseStore`/`ApprovalGrantStore` 及其 Postgres 实现；`TurnRunner` 的会话闸、
取消标记与卡住通知，以及会话审批授权改为跨副本共享。cloud schema 增加
`cloud_turn_lease`/`cloud_approval_grant`。真实 PG 集成测试 6/6 通过；默认测试
1773 → 1775（PG 用例需 DSN）。TurnQueue/SteerMailbox 仍是进程内状态。

## R67 审计修复第一轮：安全与数据边界（2026-11-18）

- WebFetcher 逐跳 SSRF + 有界响应体；Run API/工具账户隔离 + cloud 共享 RunStore；
- P0-3 长任务共享状态：新增 `JobStore`（local `runtime/jobs` 文件实现，cloud `cloud_job` + V25），
  回测/批量评分/预计算/回填的进度与取消跨副本可见；启动钩子把残留 RUNNING 改成 INTERRUPTED；
- P1-4 LLM 历史重放改为异步 run（`diagnosis.replay`），路由从 `/api/backtest/*` 迁到
  `/api/diagnosis-replay/*`；提交按股票数 × 交易日估预算（上限 60 次诊断），结果落对象存储；
- P1-8 运行时配置收口到容器 `SymbolSource`：`AGENT_SCHEDULER_*` 改为配置链的一层，
  分析师预算 / LLM 并发槽位由启动钩子初始化；新增启动期例外清单与 `ConfigSourceGuardTest`；
- P2-1 前端 `:deep`：全局样式改回普通选择器（R67 首批），并新增
  `check-vue-styles.mjs` 接入 npm/Maven 构建，非 scoped `:deep` 直接失败；
- P2-2 OpenAPI schema：文档改为路由表 + `ApiContracts` 生成，含 components/参数/
  请求体/响应/ErrorBody；48/154 条操作已建模，其余显式 `x-unmodeled`，覆盖率与
  真实响应一致性均有测试钉住；
- P2-3 大文件首批拆分：`SessionHandlers` 按生命周期/队列/审批/问题拆成 4 个文件；
  `ActionGrounding` 的静态规则表移到 `ActionRules`（匹配逻辑 894 → 435 行）；
- P2-4 重复代码收敛：PM 规范化/因子读分/组合 codec/记忆 decode/时长解析/EastMoney
  请求样板/AbilityContext 转换各收敛到单一实现；Ability legacy 注册路径已删除，
  统一走 `toolsFor`；
- P2-5 质量门：前端 Vitest 10 例（安全 URL/HTML 转义/Markdown/引用渲染）；
  JaCoCo `-Pcoverage` + 关键模块覆盖率下限，CI 改为 `-Pcoverage clean verify`；
- P2-5 收尾：port contract suite（RunStore/JobStore/记忆/组合 各跑 local 与
  Postgres，共 40 例）；格式门 `scripts/check-format.py` 接入 verify；
- P2-6 依赖与仓库卫生：第三方版本统一到根 dependencyManagement（模块 pom 无字面
  版本，新增守卫）；清理 H2 残留文档/注释；jar 大小/测试数改为以构建输出为准；
- P2-3 第二批：`TuiMain` 抽出会话/定时任务控制器（2497 → 2298）；
  `AgentMemoryStore` 抽出 `MemoryPromptRenderer`（1225 → 1029）；
- P2-3 第三批：`TuiMain` 抽出 `TuiApprovalController`（2298 → 1945）；
  `AgentMemoryStore` 抽出 `MemoryText`（1029 → 736）；
- P2-3 第四批：`LlmClientDefault`（1092 → 569）拆成 `LlmRequestBuilder` /
  `LlmHttpTransport` / `LlmRetryPolicy` / `LlmResponseParser`，客户端只做 facade；
- P2-3 第五批：`FactorPrecomputeService`（1013 → 488）抽出就绪探针 / 市场上下文 /
  单股计算 / 边算边写 writer / 进度跟踪五个协作者；
- P2-3 第六批：`AttributionStore`（874 → 399）拆成角色判责 / 节点归因 / 决策账本写读 /
  失效计数 / 账户库底座六个协作者；
- P2-3 第七批：`TurnRunner`（844 → 538）与 `TurnExecution`（848 → 632）拆出历史 / 心跳 /
  上下文 / transcript / 接地 / 事件六个协作者；`TurnExecution` 伸缩构造器改为 builder；
- P2-3 第八批：`ChatView.vue`（1063 → 573）拆出消息列表 / 进度条 / 审批卡 / 问题卡 / 归档箱
  五个组件、事件流 composable 与两个 utils；前端测试 10 → 23；
- P2-3 第九批：`TuiMain`（1945 → 1502）抽出报表/回测命令组与独立问题控制器；
- P2-3 第十批：`TuiMain`（1502 → 1225）抽出忙时插话（`TuiBusyInput`）与队列跟随（`TuiQueueFollow`）；
- P2-3 第十一批：`TuiMain`（1225 → 919）把 ask/TurnGate/queuedTurns 抽成 `TuiTurnStream`；
- P2-3 第十二批：`TurnFactory`（596 → 491）抽出 `TurnSteerInbox` 与 `TurnQueueDrain`；
- P2-3 第十三批：`TurnFactory`（491 → 354）抽出 `TurnInteractive` 并收敛收尾规则；
- P2-3 第十四批：`TuiMain`（919 → 880）抽出 `TuiHttp`，P2-3 大文件清单收口；
- P2-3 第十五批：`TurnExecution`（632 → 518）把 body 闭包拆成 TurnSetup / TurnFreshnessAlerts / TurnOutcomeAssembler；
- P2-3 第十六批：`TuiMain`（880 → 745）抽出 `TuiRepl`（循环 + 命令分发）；
- P2-3 第十七批：`TuiMain`（745 → 616）抽出 `TuiCommands`（面板与查看类命令）；
- citation scheme 白名单、DataFeed asOf、审批授权 TTL、analyst JSON 去重；
- 自选/组合/记忆/画像版本 CAS，记忆缓存 5s TTL；
- 架构守卫升级为 SCC + FQN 扫描；文档/模块表/前端样式修正；测试 2214 → 2317。

---
