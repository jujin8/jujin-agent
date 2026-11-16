# turnId 贯穿与 run_result 有界结果（P0-3）

> 2026-11-16。目标有两个：
> 1. 一次用户提问产生的消息/模型增量/工具/状态事件共享一个稳定 `turnId`；
> 2. 长任务（full 深挖）的完整正文留在对象存储，模型通过
>    `run_result(runId, offset, maxChars)` 分页读取，而不是把全文塞回上下文。

## 1. 为什么需要 turnId

旧时间线只有会话级 `seq`。前端要判断“这条工具事件属于哪次提问”，只能靠事件顺序
和“最后一条 message”猜：

- 一轮里多次模型调用 + 并行工具，工具事件会夹在两条正文之间；
- 异步排队、steer、HITL resume 之后，顺序不再是“user → assistant”这么简单；
- SSE 重连回放时，客户端可能同时收到上一轮尾部与新轮头部。

`turnId` 把归属变成**值**，不靠位置推断。它同时是未来 rewind、子代理事件、
按轮计费/审计的前置条件。

## 2. turnId 的生命周期

### 2.1 生成

- 普通 `/api/chat`、异步、定时任务、HITL resume：`TurnRunner.run` **抢到会话闸之后**
  生成 `t_<uuid>`；
- 单请求 SSE：`ChatStreamHandlers` 在写 `turn_start` 前生成，并通过
  `TurnFactory.runInteractiveStreaming(..., turnId)` 传给执行侧；两边必须是同一个值。
- 被会话闸拒绝的请求不生成轮次（不会留下一个空 turnId）。

`TurnRunner.Result` 返回 `turnId`；`TurnFactory.TurnOutcome` 同样带回，HTTP 响应
（同步聊天/审批 resume）会输出该字段。

### 2.2 写入

`SessionRecorder` 现在可以绑定一个 turnId（构造函数第 5 个参数）。绑定后它写出的
**所有**事件都会在 data 里补 `turnId`：

| 事件 | 是否带 turnId |
|---|---|
| `turn_state`（RUNNING/IDLE/AWAITING_USER） | 是 |
| `turn_started` / `model_responded` / `model_delta` | 是 |
| `tool_started` / `tool_finished` / `tool_ledger` | 是 |
| `message`（user/assistant） | 是 |
| `approval_requested` / `question_requested` / `context_rebuild` | 是（由当轮记录器写入时） |
| `turn_bill` | 是（显式用同一 turnId 的记录器写） |

`message` 还支持显式 turnId 重载：`TurnFactory` 在轮次外写 user/assistant 时使用。
`PendingQuestions.answer` 把回答消息挂到原问题的 turnId；`steer` 把补充消息挂到
当前正在执行的 turnId。HITL resume 是**新的一轮**，会生成新的 turnId，不复用暂停轮。

### 2.3 不改变事件类型

turnId 是 `data` 里的可选字段，不新增事件类型、不改变已有事件的语义。旧事件没有
该字段，消费方必须按“缺失 = 老数据/轮次外事件”处理。

会话历史 API 的 message 也带回 `turnId`；`SessionStore.Message` 增加同名字段。

### 2.4 前端

- `ChatMsg.turnId` 从 `/api/chat` 响应和历史 API 读取；
- Web 消息列表用 `turnId + role + index` 生成 key，不再只用数组下标；
- 会话事件流的工具进度按 turnId 归属：迟到的旧轮事件不能改写新一轮的工具列表；
- 工具开始/结束在进度条下显示为 chip（`tool_started` / `tool_finished`）。

## 3. run_result

### 3.1 数据分层

| 层 | 内容 | 入口 |
|---|---|---|
| `RunStore` | 状态、进度、**短摘要**（`DiagnosisSummary`） | `run_status` / `/api/runs/{id}` |
| ObjectStorage | **完整正文**（Markdown，`runs/<runId>.md`） | `run_result` |
| 会话工具台账 | 本次 `run_result` 返回的分页正文（≤8k） | `get_tool_evidence` |

full 深挖成功时：

1. 先把完整正文写入对象存储；
2. 再 `finish(SUCCEEDED, summary)` —— 客户端看到 SUCCEEDED 时全文已经可读；
3. 若取消/中断抢先落终态，删除这份孤儿全文；`run_result` 只对 SUCCEEDED 读取全文；
4. 对象写失败只记 WARN，run 仍算成功；`run_result` 会明确回退到 run 摘要并标注
   “未找到对象存储里的全文”，不把摘要冒充全文。

完整正文由 `DiagnosisFullReport` 生成：决策/置信度/仓位 + 投资计划/交易/风险/退出/
建仓 + 辩论 + 所有分析师原文。摘要仍由 `DiagnosisSummary` 生成，保持短。

### 3.2 工具契约

```text
run_result(runId, offset=0, maxChars=4000)
```

- `offset` 负数 → 失败；非整数 → 失败（不静默忽略）；
- `maxChars` 默认 4000，单次上限 8000；超出部分通过 `nextOffset` 继续；
- run 不存在/格式错误 → `FAILED`；
- run 尚未终态 → 返回状态 + “还没有结束”，不读取半成品；
- 输出带 `runId/标题/状态/全文长度/本次区间`，分页时附 `nextOffset`；
- `run_status` 的结论后面追加一句“全文用 run_result 分页取”，避免模型反复拉全文。

`run_result` 是 READ 工具，不触发审批；它和 `run_status`/`run_cancel` 一样在
能力池非空时按固定顺序出现，不在会话中途增删。

### 3.3 为什么不在 run_status 里返回全文

`run_status` 会被模型在每个轮询周期调用。若它返回几万字：

- 每轮都重复占用上下文，压缩器被迫折叠真正有用的结论；
- 工具台账保存全文，下一轮摘要仍然很长；
- 前端“看一眼进度”变成一次大传输。

因此 run_status 只给状态和摘要；全文是**显式、分页、按需**的第二次调用。

## 4. 测试与验证

- `SessionRecorderTest.turnIdIsStampedOnEveryEventAndHistoryProjection`：绑定记录器写出的
  6 条事件全部带同一 turnId，历史投影也带；
- `SessionRecorderTest.noTurnIdMeansNoFakeField`：未绑定轮次不伪造字段；
- `TurnFactoryTest`：同步一轮 user/assistant 消息共享 outcome.turnId；
- `ChatStreamHandlersIntegrationTest`：SSE 的 turnId 与落盘消息/事件一致；
- `ApprovalHandlersTest`：暂停轮有 turnId，resume 返回新 turnId 且不复用旧值；
- `ChatSessionArchiveTest`：历史 API 带回 turnId；
- `DiagnosisRunServiceTest.fullResultIsStoredAndPaged`：全文进对象存储，4k 分页；
- `DiagnosisToolSurfaceTest.runResultReadsBoundedPage...`：上限、非终态、缺参、坏 id；
- `DiagnosisToolSurfaceTest.runResultFallsBack...`：对象缺失时明确回退摘要。

全量：Agent **2067 passed / 0 failed / 3 skipped**；路由保持 **145**（本项不加 HTTP 路由）。

## 5. 非目标 / 已知边界

- turnId 只写进事件 `data`，没有升级 `EventProtocol.Envelope` 的版本；旧客户端忽略它即可；
- 没有“按 turn 查询事件”的 HTTP 端点，前端仍消费整条会话流并按字段分组；
- `run_result` 目前只覆盖 diagnosis run；回测/批处理有自己的结果入口，不强行套同一工具；
- 完整正文会整体读入内存后按字符切片（对象存储端口只有整对象 get）；若未来单篇达到
  几十 MB，需要给 ObjectStorage 增加 Range 读取；
- 事件流压缩后旧 turnId 仍保留在 message/tool 事件中；turnId 不参与压缩决策。
