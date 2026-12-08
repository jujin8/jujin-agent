# HITL pending / resume 闭环（P0-1）

> 状态：已完成（2026-11-16，R21）
> 目标：写工具需要审批时，循环**暂停在一批 tool calls 之前**；用户按 call 决策后，
> 只执行用户批准的原调用并继续，不重发原用户消息。

## 1. 状态机

```text
正常回合
  └─ 模型返回 tool_calls
       ├─ 全部 ALLOW/DENY → 照常执行
       └─ 有 ASK
            → HITL_PENDING（本批一个工具都没执行）
            → approval_requested
            → AWAITING_USER
                 ├─ 每个 ASK：approval_decided(granted)
                 ├─ 整批齐备 → resume 原 tool calls
                 │      ├─ 执行成功 → MODEL_DONE / 下一批
                 │      └─ 新 ASK → 新的 approval_requested
                 └─ TTL 到期/被新轮次取代 → approval_expired
```

关键点：

- 暂停发生在**执行之前**；pending 的 transcript 只有 `assistant(tool_calls)`，没有已执行工具；
- 恢复只重放 pending 的精确 calls，不重放原 prompt，不重新调用模型决定“要不要做”；
- 同一批的 `ALLOW` / `DENY` 调用也在暂停时保留，resume 时按原 gate 结果执行/拒绝；
- 待审批期间新用户输入被拒绝，不会写进历史。

## 2. 运行时

`AgentLoop`：

- 新增 `StopReason.HITL_PENDING`；
- `Outcome.pendingCalls` 保存 `callId/toolName/args/gateDecision`；
- 模型返回一批 calls 后先做审批预检；有 ASK 就返回，不执行任何调用；
- 新增 `runResume(model, registry, transcript, approvals, cancelled, steer)`：
  1. 执行 `approved=true` 的精确 calls；
  2. 被拒绝的写入 `ToolResult.denied`；
  3. 把 tool results 接回 transcript；
  4. 不追加 user，直接从下一轮模型调用继续。

## 3. 事件

```text
approval_requested
  approvalId / assistantText / calls[{callId,tool,args,decision}] / turn

approval_decided
  approvalId / callId / granted

approval_expired
  approvalId / reason

approval_resumed
  approvalId
```

事件流是唯一真相，`PendingApprovals` 每次折叠出最新批次；不新增审批表。

## 4. API

```text
GET  /api/sessions/{id}/approvals/pending
POST /api/sessions/{id}/approvals/{approvalId}/decide
```

决策 body：

```json
{"callId": "call_1", "granted": true, "hitl": true}
```

行为：

- 单次决策 → `approval_decided`；未齐备返回 `resumed:false` + 当前批次；
- 整批齐备 → 同步调用 `resumeApproval`；成功返回 `resumed:true` + 最终文本；
- 同决定重复提交幂等；换决定 `409 APPROVAL_CONFLICT`；
- TTL 过期 `409 APPROVAL_EXPIRED`；
- 会话忙等未开轮：保留决策，返回 409，可稍后重试；
- 旧 `/api/sessions/{id}/approvals`（按工具授权）保留，但新的 HITL 卡使用 callId 接口。

待审批期间：

- `POST /api/chat` / `chat/async` 返回 `409 APPROVAL_PENDING`，不写 user 消息；
- `steer` 返回 `REJECTED / APPROVAL_PENDING`。

## 5. UI

- ChatView：收到 `approval_requested` 显示审批卡（工具名、参数摘要、允许/拒绝）；
- 每个 ASK 调用独立决策；全部决策后等待 resume 文本；
- 输入框在 pending 时禁用；
- TUI：流末读取 pending，按工具询问，调用新的 decide 接口，不重发原消息；
- 旧服务端没有 pending 事件时，TUI 才回退旧授权路径。

## 6. 测试

```text
AgentLoopHitlTest
  pauseDoesNotExecuteAndResumeExecutesApprovedCall
  deniedCallIsReturnedAsToolResultWithoutExecution

PendingApprovalsTest
  decisionFlowIsPerCallAndIdempotent
  unknownApprovalAndCallAreExplicit

ApprovalResumeTest
  pendingThenResumeExecutesApprovedCall
  （含待审批期间拒绝新输入）

ApprovalHandlersTest
  pendingAndDecideResumeOverRoutes

TuiRendererTest
  approvalEventsShowPendingTool
```

## 7. 边界

- 本版是**按调用审批**，不会因为批准一次就永久放行该工具；要“记住”由后续产品决定；
- 恢复是同步 HTTP；长工具调用会让 decide 请求等待，后续可改为异步 + SSE；
- 新用户输入在 pending 期间拒绝；用户必须决策或等待过期；
- BFF V1 流式聊天不支持 HITL（`options.hitl=true` 被拒绝），本闭环用于本地 Agent API；
- 工具集合在暂停与恢复之间必须稳定（P0 的规则）；新增/删除工具会导致原 call 无法恢复。
