# 跨项目 Agent 机制审视：Cindy / SolonCode / Solon-AI

> 状态：研究结论（2026-11-16）；**本文只给判断与先后顺序，不代表已排期实现**。
> 视角：站在 jujin-agent 当前形态（投顾对话 + 诊断 DAG + 定时任务 + BFF SaaS）上，
> 只收“能补真实缺口、且不会把现有边界搅乱”的机制。
> 证据：三个同级仓库的源码/文档；jujin 现状以当前代码与 `docs/refactor-state.md` 为准。

## 0. 结论先行

jujin 已经吸收过一轮 Cindy 的会话/提示词设计，也完成了输入接纳、独立问题、
上下文重建、归档/恢复/永久删除。继续照搬“另一个 Claude Code”没有收益。

**最值得做的不是更多 Agent 框架，而是三件产品级闭环：**

1. **HITL 从“授权记忆”升级为“按调用挂起 + 可恢复”**；
2. **定时任务从“到点重跑”升级为“有失败退避、自动停用、会话归属清晰”**；
3. **让事件/消息具备稳定的 turnId，并给长任务一个有界结果入口**。

之后再考虑：事件驱动盯盘、记忆索引化、会话状态快照、只读研究子代理。
**不建议**引入完整 Goal 引擎、通用 Agent Team、可写 fork、coding-agent workspace/checkpoint。

## 1. 评分表

| # | 机制 | 主要来源 | jujin 现状/缺口 | 适配成本 | ROI |
|---|---|---|---|---|---|
| 1 | 按 tool-call 的 HITL 挂起 + resume | Solon-AI `harness-core/docs/hitl.md`；SolonCode 运行模式 | 有 `ApprovalPolicy`/授权记忆，但没有待审批 callId、批量和续流；过期卡可能重跑原问题 | M | **最高** |
| 2 | 定时任务失败退避 + 自动停用 + 会话类型 | Solon-AI `harness-loop`；SolonCode `AutomationManager`/`SessionMeta` | 失败仍按原 cron 无限重跑；`schedule-*` 会话无类型、删除任务后成孤儿 | M | **高** |
| 3 | `turnId`/`runId` 贯穿事件 + 长任务有界结果 | SolonCode SAEP；Cindy run/transcript 契约 | 消息事件无稳定 turnId；`run_status` 只有摘要，没有 `run_result`/分页 | S–M | **高** |
| 4 | 事件驱动盯盘（事件只是门铃） | Cindy `schedule-webhook-trigger.md` | 只有 cron + 价格通知；价格/公告不会唤醒 agent | M–L | 高（产品） |
| 5 | 记忆索引化/压缩摘要沉淀 | Cindy memory `types/storage/system-prompt` | 已是账户级、上限 300 条、每轮注入有界全文；token 成本可控，但无索引/摘要类型 | S–M | 中 |
| 6 | 会话状态快照 + 队列 claim/generation | Solon-AI `SessionStatus`/`harness-queue` | `TurnState` + 分散的 queue/steer 计数；无单一“能否接单”读口，无队列领取凭证 | M | 中 |
| 7 | 能力手册渐进披露 | Cindy ghost progressive discovery | 所有工具 schema 常驻；`Ability` 已有 description/whenToUse | M | 中（能力数增长后） |
| 8 | 只读 research/reviewer 子代理 | Cindy subagent parity；Solon-AI `TaskTalent`/`TaskWrapEvent` | 诊断 DAG 已覆盖结构化分析；无通用委派 | L | 条件性 |
| 9 | 消息级 rewind（按 turnId 截断） | SolonCode `SessionRewindService` | 无 rewind；但事件流/账单/工具台账需要先定义语义 | M–L | 条件性 |
| 10 | 持久 Goal（六态/预算/验证器） | Solon-AI `harness-goal` | jujin 已明确不学整套；单轮问答 + 定时任务已覆盖大部分 | XL | 不建议 |

## 2. P0：按调用挂起的 HITL

### 现状

jujin 的审批是**会话级授权记忆**：

```text
ApprovalPolicy 判 ASK
  → AgentLoop 不执行工具，把“需用户确认”回灌给模型
  → TurnFactory 把本轮置为 AWAITING_USER
  → 用户下一次发消息 / 调 grants 接口
  → 下一轮模型自己决定是否重发工具
```

这有三个问题：

- 没有“哪一次 tool call 在等”的稳定 id，前端只能显示工具名；
- 用户批准后，原 tool call 不会原样 resume，模型可能换参数重发；
- 过期审批卡与普通新输入没有协议级区分，服务端不能明确拒绝“续跑一张过期卡”。

Solon-AI 的 HITL 把“决策”和“续流”收成一次调用：待审批任务带 `callUuid`，
决策写入后用 `resume(true)` 继续原 trace；批未齐备返回 `HITL`，过期卡
`isHitlApplied()==false` 时必须拒绝续流（否则空提示词会把原问题重跑一遍）。

### 建议

新增一个**会话级待审批调用**投影，而不是改掉现有 `ApprovalPolicy`：

```text
approval_requested
  callId / tool / args / sensitivity / turnId / createdAt

approval_decided
  callId / decision(granted|denied) / note / at

approval_resumed / approval_expired
```

端点和状态：

```text
GET  /api/sessions/{id}/approvals/pending
POST /api/sessions/{id}/approvals/{callId}/decide
  → 记录决策；整批齐备时显式 resume 原 tool call
  → 过期/已被新轮次取代 → 409，不续流
```

边界：

- 复用现有 `ApprovalGrants` 的“同会话同工具不再问”，但 **HITL 请求本身必须独立**；
- 不允许自动 replay 原 user prompt；resume 只重放挂起的 tool_calls；
- 账单/工具台账按原 turnId 归属，不新开一轮计费；
- 与 `PendingQuestion` 分开：审批是授权，问题是产品决策。

成本 M；这是最值得先做的一项。

## 3. P0：定时任务的失败治理与生命周期

### 现状

jujin 已经有调度租约、`schedule_run`、心跳、僵尸回收、precondition、静默模式；
但失败路径仍是：

```text
失败 → store.finish(next = 同一个 cron 的下一次) → 到点继续
```

没有退避、没有连续失败上限、没有“已停用”状态；`schedule-<id>` 固定会话
在删除任务后不会归档/清理。Solon-AI loop 的对应设计是：

- 任务级连续失败计数，成功清零；
- 第 n 次失败退避 `5×n` 秒；
- 达到 `maxErrors` 自动停用，需显式 resume；
- 一次性任务跑完自动删除；
- 任务有配额、`isQuiescent` 供闲置回收；
- 删除会话时先 `engine.removeSession` 撤销任务。

SolonCode 的 automation 还给了两个可直接用的细节：

- 每个任务建专属会话，`SessionMeta` 带 `sessionType/ownerAutomationId`；
- 删除任务时**归档**专属会话而不是物理删除，避免误删历史。

### 建议

先做最小闭环，不引入完整 loop 插件：

1. `Schedule` 增加 `sessionType=AUTOMATION`、`ownerScheduleId`；
2. 增加 `failureCount/maxErrors/nextRetryAt`（或复用 run 表计数）；
3. 失败时按 `5×n` 退避，连续 N 次自动 `paused=true`，并写 `lastError`；
4. 删除任务时归档 `schedule-<id>` 会话（复用现有 `visible=false`），不直接删；
5. 增加 janitor：清理无消息、无队列、非 main、非 automation 的孤儿会话。

暂不做：逐任务 model/strategy/locale 覆盖层（需要同步计费与装配，另开一轮）。

## 4. P0：turnId / runId 与有界长任务结果

### 现状

- `ChatStreamHandlers` 已生成 `t_<UUID>` turnId，但 `SessionRecorder.message()` 不写 turnId；
- `EventProtocol.Envelope` 只有 `(v,seq,type,at,data)`，聊天事件没有稳定的轮次归属；
- 前端分组靠事件顺序和“最后一条 message”，多轮工具调用时容易错接；
- `deep_diagnosis(full)` 返回 runId，`run_status` 只有摘要；没有“按 runId 取完整结果/分页”
  的工具，长报告只能整段塞回主上下文。

SolonCode 的 SAEP 用 `runId/taskId/reasonId` 做三级归属；Solon-AI 的子代理用
`TaskWrapEvent(parentRunId/taskId/taskIndex)` 把子事件挂回父轮次。Cindy 的长任务结果
是“有界摘要 + 完整 transcript 分页”，不是一次全量返回。

### 建议

1. 给 `message` 与工具事件补可选 `turnId`（不改变已有事件类型，先加字段）；
2. 增加 `run_result(runId, offset, maxChars)`，返回有界正文/报告链接，完整内容留在
   ObjectStorage；默认不把全文塞回主上下文；
3. 前端用 turnId 分组思考/正文/工具，不再靠顺序猜。

这一项同时是 HITL resume、rewind、未来子代理事件的前置，成本低、收益面广。

## 5. P1：事件驱动盯盘（产品价值最大）

jujin 已有价格预警和 `NotifyEvent.PriceAlert`，但只发通知，不会唤醒 agent。
Cindy 的 webhook 自动化把事件当**门铃**，不是把事件正文交给模型：

- 只提取固定元数据（来源、事件名、标的、编号、时间）；
- 事件字段用 `untrustedJsonBlock` 追加到本轮，不进 system；
- 15 秒合并、同一任务单飞、两轮至少间隔 5 分钟、按 delivery id 去重；
- 忙碌时排队/重试，暂停/过期不补跑；
- 同一任务可配置 fresh / persistent 会话；
- 有每日接收上限，避免事件风暴烧模型。

对 jujin 的映射：

```text
价格突破 / 公告 / 财报 / 资金异动 / 研报更新
  → 内部 WatchEvent（先不做公网 webhook）
  → 去重、合并、最小间隔
  → 触发只读诊断或“是否值得深挖”的轻量轮
  → 结果回到原会话/通知中心
```

先做内部事件源和前置条件，暂不做任意公网 webhook；所有事件只作为**不可信提示**，
必须有行情/公告工具复核。成本 M–L，但这是从“定时播报”升级为“事件驱动盯盘”的关键。

## 6. P1：记忆索引化与 scope

jujin 的记忆已经是账户级、有 kind/去重/合并/数字修正，单条 240 字、最多 300 条，
每轮注入有 2k+600 字上限；这不是“记忆太多”的紧急问题。

Cindy 值得借的是两点：

1. **索引化注入**：system prompt 只放一行 description/index，正文按需 `memory_read`；
2. **digest 类型**：压缩时丢掉的内容沉淀为只可检索、不常驻 system 的摘要。

对投顾更重要的可能是 **scope**：

```text
account  用户偏好/风险约束（现在已有）
portfolio 组合级约束
symbol   个股结论/事件（需要新鲜度）
session  本次任务临时状态（已有事件流）
```

先做 `symbol` scope + 来源/时效字段，再做索引化；不要为了“记忆”引入向量库。

## 7. P1：会话状态快照与队列 claim

Solon-AI 把 `isBusy`、`isOccupied`、`hasPendingHitl` 分开：

- `isBusy`：有活跃流；
- `isOccupied`：不应接新回合（含 HITL 挂起、受理窗口）；
- `hasPendingHitl`：有待审批任务。

jujin 现在有 `TurnState`、`TurnLeaseStore`、分散的 queue/steer/pending question 计数，
HTTP 层靠各处判断维持 409/429。建议增加一个**只读、现算**的会话状态聚合：

```text
GET /api/sessions/{id}/status
  running / awaitingApproval / awaitingQuestion / queued / steerPending / canAccept
```

以及队列的 `claim(generation) + settle(ok)` 凭证，解决“已出队但流启动失败”只能靠调用方
自觉放回队首的问题。成本 M；不要做成第二份持久状态。

## 8. P2：能力手册、只读子代理、rewind

### 能力手册

Cindy 的 ghost/skill 渐进披露值得学，但 jujin 现在工具数量还没有到“必须网关”的程度。
先给 document/web/command/report 等低频复杂能力加 `ability_manual` 按需手册，
schema 仍常驻；等能力数继续增长再做统一工具网关。

### 只读 researcher / reviewer

jujin 已有 7 分析师 + 辩论 + Manager 的领域 DAG，**不要**把 PM subagent 化
（会重复取数、打掉 `CompletenessGate` 的前提）。若未来出现“多标的新闻整理 /
报告挑错 / 回测结果复核”，只做只读子代理：

- 独立 session、只读工具白名单、最多一层；
- 单任务结果有界（如 16k），完整 transcript 旁路分页；
- 事件必须带 `parentRunId/taskId`，否则父轮无法归组；
- 子代理审批转发到父会话，不能扩权。

Cindy 的 subagent parity 文档是最完整的参考，但成本 L，不是当前优先项。

### 消息级 rewind

SolonCode 的 rewind 不是删 session，而是按 `runId` 找锚点，链式回收
`Assistant(toolCalls)+ToolMessage`，再清对应 trace。jujin 若要做，必须改成更保守的
**事件溯源逻辑截断**：

- 追加 `message_rewind {throughTurnId}`，不物理删事件；
- 历史/模型视图从截断点之后读，审计与账单仍保留；
- 有在途轮次、未结审批、未回填账单时拒绝；
- 不自动重跑原 prompt。

这比可写 fork 安全，但仍应在 P3 评估之后再排期。

## 9. 明确不建议吸收

| 机制 | 原因 |
|---|---|
| 完整 Goal 六态/预算/验证器 | jujin 是单轮问答 + 定时任务；整套状态机会与 `TurnState`/调度重复 |
| 通用 Agent Team / PM subagent | 现有诊断 DAG 是领域资产；PM 自己调工具会重复取数、不可复现 |
| 可写会话 fork | 工具副作用、账单、审批、台账无法安全复制；P3 已评估暂缓 |
| coding-agent workspace checkpoint/LSP/ACP | jujin 不改用户代码，没有对应工作区 |
| 多 provider dialect / RAG 基座 | 当前只接 OpenAI 兼容；已有 evidence gateway/本地 RAG，不另起一层 |
| 大而全 MCP/Skill 市场 | 工具越多越需要权限/评测/消毒；先把已有能力做稳 |

## 10. 建议顺序

```text
P0-1  HITL pending/resume（M）— ✅ 已完成（R21）
P0-2  调度失败退避/自动停用 + automation session 归档（M）— ✅ 已完成（R22），
      未引入 session_type，暂以 schedule-<id> 前缀识别归属
P0-3  turnId 贯穿 + run_result 有界结果（S–M）— ✅ 已完成（R23）
P1-1  事件驱动盯盘（M–L，产品确认）— ✅ 已完成（R24，先做内部事件；不做公网入口）
P1-2  记忆 scope/index（M）— ✅ 已完成（R25，字符检索 + 有界索引，不引入向量库）
P1-3  会话状态快照 + queue claim（M）— ✅ 已完成（R26）
P2    能力手册 / 只读 research subagent / 消息 rewind（按需求）
      — 方案评估完成，见 docs/p2-evaluation.md；建议优先 P2c rewind，能力手册条件性，
        research subagent 暂缓
```

验收原则：

- 每项都先定义失败状态与负例，不把“未知”说成成功；
- 不重放带副作用的工具；
- 先加结构/契约测试，再改实现；
- 不把实验路径注册进生产装配。

## 11. 证据索引

```text
Cindy
  docs/product-rules/schedule-webhook-trigger.md
  docs/pi-subagent-parity-plan.md
  docs/ghost-progressive-discovery.md
  packages/maker-core/src/memory/types.ts
  packages/maker-core/src/memory/system-prompt.md

Solon-AI
  solon-ai-harness-core/docs/hitl.md
  solon-ai-harness-goal/README.md
  solon-ai-harness-loop/README.md
  solon-ai-harness-queue/README.md
  solon-ai-harness-steer/README.md
  solon-ai-harness-core/.../agent/TaskTalent.java
  solon-ai-harness-core/.../agent/TaskWrapEvent.java

SolonCode
  soloncode-cli/.../session/SessionRewindService.java
  soloncode-cli/.../session/SessionMeta.java
  soloncode-cli/.../session/SessionManager.java
  soloncode-cli/.../api/desktop/DesktopRunModes.java
  soloncode-cli/.../loop/AutomationManager.java
  docs/saep-2.0-refactor-blueprint.md

jujin 现状
  jujin-agent-effects/.../ApprovalPolicy.java
  jujin-agent-runtime/.../loop/AgentLoop.java
  jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduleRunner.java
  jujin-engine/engine-composition/src/main/java/com/jujin/agent/scheduler/ScheduleStore.java
  jujin-agent-session/.../SessionRecorder.java
  jujin-agent-session/.../SessionStore.java
  jujin-agent-abilities/.../diagnosis/DiagnosisAbility.java
  jujin-local-storage/.../memory/AgentMemoryStore.java
  jujin-agent-harness/.../prompt/ChatPrompt.java
```
