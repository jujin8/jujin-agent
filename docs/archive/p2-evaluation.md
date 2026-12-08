# P2 方案评估：能力手册、只读研究子代理、消息级 rewind

> 2026-11-16。本文只做评估与设计，**不修改生产代码**。
> 现状基线：R26 已完成，Agent 2095 测试通过；工具面 13 个能力 / 42 个工具
> （`GET /api/abilities` 实测）。P0–P1 已把 turnId、run_result、watch、记忆索引、
> 会话状态和队列 claim 做完，P2 的三项不再有硬前置，但都不是“必须现在做”。

## 1. 结论先行

| 项 | 价值 | 成本 | 风险 | 建议 |
|---|---|---|---|---|
| P2a `ability_manual` 渐进披露 | 低–中 | S | 手册与 schema 漂移；多一个常驻工具改变前缀 | **条件性做**：先量化工具选择错误；触发后再加一个只读手册工具 |
| P2b 只读 research subagent | 中 | L | 成本/账单归属、子会话事件、取消、和 deep_diagnosis 重复 | **暂不做**：只在出现多标的研究/报告复核的真实需求后做，且先异步 bounded |
| P2c 消息级 rewind | 中 | M | 用户可能以为工具副作用也被撤销；审批/队列/账单并发 | **可优先于 subagent**：只做事件溯源逻辑截断，不做物理删除，不自动重跑 |

**总体建议**：P2 不打包成一个版本。按触发条件独立立项；如果产品只能选一个，
优先做 **P2c rewind**（用户价值直接、成本可控），其次 P2a，最后 P2b。
P2b 不应在“能力手册还没做、事件盯盘刚落地”的同一窗口启动。

---

## 2. P2a：能力手册（渐进披露）

### 2.1 现状与证据

- 生产工具面 42 个（13 个能力），核心黄金清单 25 个；
- 每个 `ToolSpec` 已有 `description` + `whenToUse + schema`，模型已经能看到“何时用”；
- 真正缺的不是“工具说明”，而是**低频、多步骤能力的操作配方**（例：先 `read_document`（不传 name）再
  `read_document` 再 `save_report`；回测的提交/查询/取消顺序；站点配方的试抓流程）。

### 2.2 建议设计

只加 **一个** 常驻只读工具：

```text
ability_manual(topic)
  topic: document | web | report | backtest | automation | memory
```

- 工具描述只写“取某能力的使用手册”，手册正文放在
  `resources/manuals/<topic>.md`；
- 手册内容只包含：适用场景、推荐步骤、参数示例、常见失败、不要做什么；
  **不复制完整 JSON Schema**（schema 仍在工具表里，唯一来源）；
- 返回正文有界（建议 2–3k 字符），不做分页——手册是操作提示，不是长文档；
- 手册加载失败/未知 topic 返回明确错误，不静默回退；
- 工具名固定、顺序固定，不按对话动态增删；注册点与 `get_tool_evidence`/
  `ask_user` 同一层（能力池非空时常驻）。

### 2.3 边界

- 手册是**文档**，不是可执行指令；不得覆盖 system prompt；
- 手册不得包含写操作授权/绕过审批的说明；
- 测试：
  - 每个 manual topic 必须映射到真实能力/工具（防止改名后手册腐烂）；
  - 每个手册不超过预算；
  - 手册工具是 READ，不触发审批；
  - 工具顺序 golden 更新一次，显式接受前缀缓存失效。

### 2.4 触发条件（不满足就不做）

满足任一：

1. 真实会话评测中，低频能力出现“选错工具 / 参数漏字段 / 步骤顺序错”≥ 一定阈值；
2. 工具数继续增长到 ~50+，单靠 description 已明显挤占上下文；
3. 运营/用户明确要求“能力使用说明”。

当前没有量化证据表明 42 个工具已造成选择错误，所以 **P2a 暂缓**。先做手册内容
（文档）比先加工具更便宜；只有内容真的被需要时才加 `ability_manual`。

---

## 3. P2b：只读 research subagent

### 3.1 为什么不直接复用 deep_diagnosis

`deep_diagnosis` 是**领域 DAG**：7 分析师 + 辩论 + PM，输入是股票代码，输出是诊断结论。
“多标的新闻整理 / 报告挑错 / 回测结果复核”是**通用研究任务**，输入是问题/文档，输出是
带引用的摘要；强行塞进 DAG 会重复取数、打掉 `CompletenessGate` 的前提。

### 3.2 建议形态：异步、单层、只读

不做“父轮内同步等一个子代理”（会占满父轮上下文与工具超时），也不做多级 Agent Team。
建议：

```text
research(question, symbols?, maxSeconds=60)
  → 立即返回 taskId（不阻塞父轮）
research_status(taskId)
research_result(taskId, offset, maxChars)
research_cancel(taskId)
```

- 子任务落在独立会话 `research-<taskId>`；
- 子事件带：`taskId`、`parentSessionId`、`parentTurnId`、`depth=1`；
- 子轮 `turnId` 仍由 `TurnRunner` 生成，父轮通过 `parentTurnId` 归组；
- 父轮只拿到 **有界摘要**（建议 ≤4k）；完整 transcript 留在子会话/对象存储，
  用 `research_result` 分页（与 P0-3 `run_result` 同一思路，不把全文塞回父上下文）。

### 3.3 只读白名单与预算

- 允许：`READ` + `NETWORK`（行情、公告、web_search/web_fetch、doc_search）；
- 禁止：所有 `WRITE`（自选/画像/记忆/报告/定时任务）、`ask_user`、`deep_diagnosis`、
  `run_backtest`、`schedule_*`、`research` 自身（禁止递归）；
- 用 `ApprovalPolicy.unattended(Set.of())` + `denyTool(...)`，不产生 ASK；
- 单任务：最多 60–90 秒、最多 1 层、同一账户最多 2 个并发、每日任务上限；
- 父轮取消必须传播到子任务；子任务结束写 `research_*` 事件并释放并发槽；
- 账单：子轮独立 `turnId`，账单必须带 `parentSessionId/parentTurnId/taskId`，
  由父账户扣费；不能出现“子代理免费”或“父轮重复计费”。

### 3.4 风险与结论

- 和 `deep_diagnosis` 的边界需要产品定义：什么情况下用 research，什么情况下用诊断；
- 子会话列表/SSE/审批/账单/前端卡片都要理解 parent/taskId，改动面 L；
- 当前没有真实的多标的研究需求数据；**不建议现在做**。
- 若批准，先做 **只读、异步、最多一层、单账户 2 并发**的 MVP，不做可写子代理、
  不做子代理再嵌套、不做跨账户。

---

## 4. P2c：消息级 rewind（推荐优先评估落地）

### 4.1 语义

“回到某条 assistant 回答” = **在事件流追加一条截断标记**，历史/模型视图不再包含该轮
之后的对话；**不物理删除事件**，审计、账单、工具台账保留。不回滚工具副作用，不自动重跑。

### 4.2 API

```http
POST /api/sessions/{id}/rewind
{ "throughTurnId": "t_...", "reason": "重新问估值口径" }
```

返回：

```json
{
  "rewound": true,
  "throughTurnId": "t_...",
  "cutSeq": 123,
  "hiddenTurns": 2,
  "note": "只回退对话上下文；报告、记忆、自选、账本等副作用不会撤销"
}
```

规则：

- `throughTurnId` 必须是**已完成**的 assistant 轮；找不到/不是当前会话 → 400/404；
- 目标之后还有未结审批、排队、插话、运行中轮次 → 409，先处理；
- 目标之后有待答问题 → 409（问题属于未完成的交互）；
- 只允许同账户；不跨会话；
- 同一会话可重复 rewind，最新 `message_rewind` 生效；不提供“撤销 rewind”。

### 4.3 事件与投影

新增事件：

```text
message_rewind {
  throughTurnId, cutSeq, hiddenTurns, reason, at
}
```

- 事件 append-only；`SessionStore` 不删旧事件；
- `TurnRunner.conversationHistory`：读取最新 rewind，只取 `seq <= cutSeq` 的
  message / tool ledger / evidence；
- `GET /api/chat/history`：返回截断后的 messages，并附
  `rewoundThroughTurnId`、`rewoundAt`、`hiddenMessageCount`；
- SSE：广播 `message_rewind`；前端收到后重新加载历史，清掉截断后的临时消息；
- 工具台账/证据编号不重置：保留的 assistant citations 仍可显示；但截断后的
  tool events 不注入下一轮；旧 `[E#]` 不当作新证据。

### 4.4 前置条件与负例

使用 P1-3 的 `GET /api/sessions/{id}/status`：

- `running=true` → 409 `SESSION_RUNNING`；
- `awaitingApproval=true` → 409 `APPROVAL_PENDING`；
- `queued>0 || inflight>0` → 409 `SESSION_QUEUED`；
- `steerPending>0` → 409 `STEER_PENDING`；
- `awaitingQuestion=true` → 409 `QUESTION_PENDING`；
- 会话不存在 → 404；
- 目标不是 assistant 完成轮 → 400 `NOT_A_REWIND_ANCHOR`。

并发不是事务级：检查与 append 之间可能有新事件；第一版用会话闸/短临界区，失败时
不写标记并明确提示“稍后重试”，不做静默半截 rewind。

### 4.5 副作用边界（必须在 UI 明示）

rewind **只改模型看到的对话上下文**，以下不会撤销：

- 已保存报告 / 投喂文件；
- 记忆写入、自选、画像、定时任务；
- 决策账本、回测结果、账单；
- 已执行的工具副作用。

UI 确认框必须列出这几类；不提供“撤销所有操作”的承诺。若用户需要撤销副作用，
那是另一套显式补偿动作，不在 rewind 里伪装。

### 4.6 测试与验收

- 截断投影：target 前保留、target 后隐藏；多轮/工具/证据/引用；
- 最新 rewind 生效；重复 rewind；不物理删除事件；
- 五种负例（running/HITL/queue/steer/question）；
- 截断后新 turn 从新的 `turnId` 开始，事件 seq 继续递增；
- 历史 API 的 hidden 数量和 UI 提示；
- 账单/账本事件仍在事件流中（审计不丢）。

### 4.7 成本与结论

**M**。核心改动在 SessionStore 投影 + 一个 handler + 前端确认；不需要新表、不需要
复制 session。它依赖 P0-3 turnId 和 P1-3 status，二者已完成。建议作为 P2 的首选实现，
但必须先由产品确认“副作用不撤销”的文案。

---

## 5. 推荐顺序与触发条件

```text
P2c rewind（M）       用户明确要“回到某轮重问”；状态/审批/队列负例先做
P2a ability_manual（S）工具选择错误有数据，或工具数 > ~50；先写手册再考虑加工具
P2b research（L）      出现真实多标的研究/报告复核需求；只读、异步、最多一层
```

不建议：

- 把三项打包成“P2 大版本”；
- 先做 research 再做 rewind（research 的账单/父子会话成本更高，收益更不确定）；
- 做可写 fork / 子代理嵌套 / 自动重跑 rewind 前的 prompt。

## 6. 代码入口（若后续实施）

| 项 | 入口 |
|---|---|
| ability_manual | `harness/ability/AbilityCatalog`、`TurnExecution` 工具注册、`resources/manuals/*.md` |
| research | `TurnRunner`、`TurnExecution`、`RunStore`/`ObjectStore`、`SessionStore`、`NotifyEvent`、BFF 聊天协议 |
| rewind | `SessionStore`/`SessionStorePort`、`TurnRunner.conversationHistory`、`ChatHandlers.GetHistory`、`SessionHandlers`、`ChatView.vue` |

## 7. 最终建议

- **本轮不改生产代码**，只确认设计；
- 若排期，先做 **P2c rewind**（只做逻辑截断，副作用不撤销）；
- P2a 等工具选择/上下文数据触发，先写手册内容而不是先加工具；
- P2b 等真实研究需求，且必须从只读异步单层 MVP 开始。
