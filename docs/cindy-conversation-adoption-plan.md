# Cindy 会话机制吸收实施计划

> 目标：把 Cindy 中与 LLM 对话机制相关的、适合 jujin 的设计落成可执行计划。
> 不照搬 Cindy 的多 harness 适配层，只吸收会话边界、恢复语义和输入状态机。
>
> 状态：**P0 已完成（2026-11-16，R13）**；**P1 上下文重建已完成（2026-11-16，R14）**；
> **P1 输入接纳语义审计已完成（2026-11-16，R15）**；**P2 独立用户问题已完成
> （2026-11-16，R16）**；**P3 只读 fork/rewind 已评估、不排期实现（R17）**。

## 0. 结论先行

| 设计 | 优先级 | 结论 |
|---|---|---|
| 工具可见面在会话内稳定 | P0 | **立即做**，当前 `get_tool_evidence` 条件注册是确定性问题 |
| 上下文压缩失败后的重建状态 | P1 | **已完成（R14）**：`ContextRebuild` + 有界交接 + 失败上限 |
| 输入接纳的 accepted/queued/unknown 语义 | P1 | **已完成（R15）**：审计 + 两个历史污染缺口修复 |
| 用户问题独立于 turn | P2 | **已完成（R16）**：事件流问题卡 + 显式 continuation |
| 会话 fork / rewind / branch | P3 | **评估完成（R17）**：推荐只读快照，当前不排期 |
| 多引擎 prompt parity | 不做 | 当前只有一套 harness |

实施顺序必须是：

```text
P0 工具表稳定
  → P1 上下文重建
  → P1 输入投递审计（已完成）
  → P2 独立用户问题（已完成）
  → P3 fork/rewind（仅评估）
```

---

## 1. P0：工具可见面稳定

### 问题

`TurnExecution` 当前只在存在历史工具台账时注册 `get_tool_evidence`：

```java
if (!toolLedger.isEmpty() && !tools.has(ToolEvidenceTool.NAME)) {
    tools.register(new ToolEvidenceTool(toolLedger));
}
```

第一轮没有台账时工具表中没有它，第二轮有台账后它出现。工具名/顺序变化会让：

- OpenAI/兼容网关的提示词缓存前缀变化；
- 模型在会话中途看到不同的工具集；
- 测试只覆盖单个 turn，无法发现跨 turn 漂移。

### 改法

1. **能力池非空时始终注册** `get_tool_evidence`，台账为空时也能调用；空能力池仍保留 NO_TOOLS 诊断。
2. 空台账调用返回明确结果，例如：

```text
当前会话还没有历史工具证据；先调用其他工具再使用本工具。
```

3. 保持工具注册顺序稳定：`get_tool_evidence` 放在所有能力工具之后，固定位置；
4. 不在 `AgentLoop` 运行中增删工具；本轮 `specs` 仍是启动快照；
5. `ToolEvidenceTool` 构造器继续接受空 `ToolLedger`，不引入单次专用壳。

### 涉及文件

```text
jujin-agent-harness/.../loop/TurnExecution.java
jujin-agent-harness/.../tool/ToolEvidenceTool.java
jujin-agent-harness/.../loop/ToolLedgerWiringTest.java
jujin-agent-runtime/.../tool/ToolRegistry.java（只读验证，不改语义）
```

### 验收

- 连续两轮工具名列表完全相同（有/无台账都一样）；
- `get_tool_evidence` 在空台账时返回可读结果而不是“未知工具”；
- `ToolRegistry.specs()` 在同一轮启动后不可变；
- 现有 `ToolLedgerWiringTest`、`TurnExecutionTest`、全量 `mvn verify` 通过。

工作量：**S**。

---

## 2. P1：上下文压缩后的重建状态（已完成，R14）

### 现状

`ContextCompressor` 已经是确定性压缩：

- 工具组不拆配对；
- 保护最后一条 user 和最近工具组；
- 压完仍超预算，`AgentLoop` 返回 `CONTEXT_OVERFLOW`。

缺口不是“再压一次”，而是**失败后的会话恢复状态**：现在下一轮仍会从同一份历史重建，可能反复撞同一面墙。

### 目标状态机

```text
HEALTHY
  └─ 压缩成功 → COMPRESSED
       └─ 仍超预算 → REBUILD_REQUIRED
            └─ 下一次发送 → REBUILDING
                 ├─ 成功 → HEALTHY
                 └─ 失败 → FAILED（显式失败，不无限重试）
```

状态只描述“当前上下文能否继续使用”，不要和 `SessionStore.TurnState`（IDLE/RUNNING/AWAITING_USER）混成一个枚举。

### 改法

1. **事件落盘**
   新增会话事件：

```text
context_rebuild
  state: required | rebuilding | completed | failed
  reason: overflow | compact-error
  beforeChars / afterChars
  attempt
```

   事件流仍是唯一真相；不新增第二份会话元数据表。

2. **失败分类**
   - `ContextCompressor` 返回 `stillOver=true` → `required`；
   - 压缩抛异常 → 先记 WARN，按本轮失败处理，不静默继续；
   - 同一进程内连续失败达到上限 → `failed`，停止自动重建；
   - 手动/显式新会话可以重置状态。

3. **有界交接**
   重建时不重放全部旧 transcript：

```text
最近 N 条 user/assistant
+ ContextDigest 的摘要
+ 预算内的关键事实/工具摘要
+ 当前用户新输入
```

   继续禁止：

   - 重放已执行的工具副作用；
   - 克隆原用户请求自动重发。

4. **恢复入口**
   - 下一轮 `TurnRunner`/`TurnFactory` 读取 `context_rebuild=required`；
   - 先构建 bounded handoff，再调用 `AgentLoop`；
   - 成功后写 `completed`，失败写 `failed`；
   - 前端/CLI 通过事件流展示“上下文已重建”，不静默。

5. **不做自动 replay**
   第一版不自动续跑旧请求。用户下一次发送时重建；如果以后增加自动续跑，只发 `CONTINUE` 指令，绝不重放原 prompt 或工具调用。

### 涉及文件

```text
jujin-agent-runtime/.../loop/AgentLoop.java
jujin-agent-runtime/.../core/StopReason.java
jujin-agent-runtime/.../context/ContextCompressor.java
jujin-agent-runtime/.../context/ContextDigest.java
jujin-agent-harness/.../loop/TurnRunner.java
jujin-agent-harness/.../loop/TurnFactory.java
jujin-agent-session/.../SessionEventType.java（或现有类型扩展）
```

### 验收

- 构造“压缩后仍超预算”的 transcript，确认 `CONTEXT_OVERFLOW` 仍是显式终止；
- 下一轮只使用 bounded handoff，不包含旧工具原文；
- 不重复调用有副作用的工具；
- `context_rebuild` 事件在 `required → completed/failed` 上有序出现；
- 连续失败有上限，不会无限重试；
- 全量测试和真实会话 SSE 冒烟通过。

工作量：**M**。

### 实施结果（R14）

- 实现类：`jujin-agent-runtime/.../context/ContextRebuild.java`；
  事件类型 `SessionEventType.CONTEXT_REBUILD`；摘要/上下文状态只读事件流，不新增表。
- `AgentLoop.Outcome` 增加 `contextBefore/contextAfter`；压缩器返回 `stillOver` 时
  `CONTEXT_OVERFLOW`，压缩器抛异常时 `COMPACT_ERROR`，两者都由 TurnExecution 写成
  `required` / `failed`。
- `TurnRunner` 在下一轮读取最新状态；`required` 或未耗尽的 `failed` 先做有界交接
  （最近 4 条 user/assistant + `ContextDigest` 摘要 + 旧对话关键数字，≤12k 字符），
  再写 `rebuilding`。TurnExecution 成功写 `completed`，再次溢出/压缩失败写 `failed`；
  最多 3 次，耗尽后不再调 body，明确提示开新会话。
- 旧工具原文在交接层被跳过；工具台账仍按 R8–R11 的摘要/按需展开路径处理，不把旧副作用
  当成当前观察。没有自动 replay。
- 验收测试：`ContextRebuildTest`（状态/上限/有界/不重放工具）、
  `TurnRunnerContextRebuildTest`（交接、completed、失败耗尽）、
  `TurnExecutionContextRebuildTest`（required/completed 事件）、`AgentLoopContextTest`
  （压缩器失败显式终止）、`TuiRendererTest`（恢复状态可见）。

---

## 3. P1：输入接纳语义审计（已完成，R15）

### 现状

jujin 已有：

- `TurnQueue`：下轮排队；
- `SteerMailbox`：同轮插话；
- `AsyncTurns.Accepted`：接受/拒绝；
- `TurnLeaseStore`：会话并发闸；
- `SessionHandlers.Steer`：`steered` / `queued` / `turn`。

这些已经覆盖大部分 Cindy 的输入协调器语义。

### 要审计的缺口

只做审计和小补丁，不重写 coordinator：

1. `POST /api/chat` 已被 Agent 接受，但 BFF/网络超时，是否可能重复提交？
2. `steer` 已经被接受但 ACK 丢失，调用方是否会把它当失败重试？
3. `queued` 与 `steered` 的响应是否明确区分，而不是靠文案判断？
4. `AWAITING_USER`（审批）与普通排队是否有清晰边界？
5. 任何 `UNKNOWN` 结果是否明确禁止自动重试？

### 目标契约

内部统一结果：

```text
STEERED   已进本轮邮箱
QUEUED    已进下一轮队列
STARTED   空闲，已开始新一轮
REJECTED  明确拒绝（可含原因）
UNKNOWN   请求已发出但结果不可确认
```

规则：

- `UNKNOWN` 不自动重试；
- 有副作用的工具结果不因网络重连而 replay；
- 用户输入和工具操作分别有身份/幂等边界；
- HTTP 409/429 与业务拒绝不能混成同一种状态。

### 涉及文件

```text
jujin-agent-harness/.../loop/TurnQueue.java
jujin-agent-harness/.../loop/SteerMailbox.java
jujin-agent-harness/.../loop/AsyncTurns.java
jujin-agent-harness/.../loop/TurnFactory.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/ChatHandlers.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/SessionLifecycleHandlers.java
jujin-bff（chat proxy，仅审计 BFF 侧超时/重试）
```

### 验收

- 现有 `TurnFactoryQueueTest` / `TurnFactorySteerTest` 覆盖三种输入归宿；
- 新增“ACK 丢失不自动重发”的测试（用 fake transport，不发真实请求）；
- BFF 代理超时不重试已派发请求；
- 文档更新 `docs/cindy-conversation-adoption-plan.md` 或会话契约文档。

工作量：**S–M**，取决于是否发现实际重试缺口。

### 实施结果（R15）

审计报告与契约见 `docs/input-admission-audit.md`。实际发现两个会污染历史的缺口并修复：

- 同步聊天和队列 drain 原先在抢会话闸前写 user 消息；忙时拒绝会留下“用户说过但没跑”
  的消息，重发还会出现两遍。现在 user 消息写在 body 内，抢到闸后才落盘。
- 空闲 steer 的 `submitInteractive` 竞态可能返回排队/拒绝，旧代码一律回 `mode=turn`；
  现在按真实受理结果返回 `QUEUED/REJECTED/STARTED`。HTTP 保留 `mode=turn` 兼容，
  新增 `retryable`；异常回 `503 mode=unknown`，明确禁止自动重发。
- BFF `/v1/chat` 确认只有一个 `http.send`，没有重试循环；超时改为
  `504 AGENT_TIMEOUT`，预流错误带 `retryable:false`，并用 stub agent 计数钉住
  “上游失败只请求一次”。
- 明确不做：端到端幂等重放、持久化 steer 去重。ACK 丢失后客户端只能查会话事件，
  不能自动重发；`Idempotency-Key` 仍是后续扩展点。

测试：Agent 2027 → 2029，BFF 15 → 16；两端 `verify` 通过。

---

## 4. P2：独立用户问题（PendingQuestion）（已完成，R16）

### 为什么要做

jujin 现在只有工具审批的 `AWAITING_USER`。审批回答的是：

```text
允许 / 拒绝
```

但投资对话经常需要：

```text
“要不要继续深挖？”
“更关心估值还是催化？”
“按哪种口径重跑？”
```

这不是审批，也不应该把整轮状态卡成 `AWAITING_USER`。

### 设计

新增会话级 `PendingQuestion`：

```text
questionId
sessionId / turnId
text
options?      // 可点选项
status: pending | answered | withdrawn
answer
createdAt / answeredAt
```

规则：

- 问题独立于 turn 生命周期；
- 未答问题不阻塞工具循环和 watchdog；
- 用户答一题不丢其他题；
- 答案通过显式 continuation 回到原任务；
- Stop 不自动续跑；
- 问题不是授权，不改变权限/审批结果；
- 问题有稳定 ID，历史可回放。

### 接口/事件

```text
POST /api/sessions/{id}/questions/{qid}/answer
POST /api/sessions/{id}/questions/{qid}/withdraw
GET  /api/sessions/{id}/questions?status=pending

事件：
question_requested
question_answered
question_withdrawn
```

前端：

- ChatView 显示问题卡；
- 作答后保留可读答案；
- 未答状态可在历史中看到；
- 与审批卡使用不同样式和语义。

### 验收

- 问题在 turn 结束后仍可回答；
- 回答一道题不影响其他题；
- Stop 不自动续跑；
- 空答案不当作回答；
- SSE 事件顺序和恢复正确。

工作量：**L**。产品确认后再排期。

### 实施结果（R16）

- 事件：`question_requested` / `question_answered` / `question_withdrawn`；
  `PendingQuestions` 从事件流折叠，不新增表。
- 工具：常驻 `ask_user`（`Sensitivity.READ`），只记录问题并返回 questionId；
  不阻塞 AgentLoop，不进入审批，不改变 `TurnState`。
- API：`GET /api/sessions/{id}/questions?status=pending`、
  `POST .../{questionId}/answer`、`POST .../{questionId}/withdraw`；回答同时写
  `[用户回答]` user 消息，下一轮模型可见。可选 `continue=true` 才显式启动下一轮，
  Stop 不自动续跑。
- UI：ChatView 问题卡支持选项/自由回答/回答并继续/忽略；TUI 渲染问题事件，流结束后支持选项/自由回答/撤回（不自动续跑）。
- 路由 137 → 140，OpenAPI snapshot 同步；测试 Agent 2029 → 2038。

---

## 5. P3：会话 fork / rewind / branch（评估完成，不排期）

### 先做只读版本

不建议第一步就支持带副作用的完整 fork。先做：

```text
从某条 assistant 消息创建只读对照分支
重放对话文本，不重放工具副作用
分支有独立 sessionId 和来源
```

后续再考虑：

- 原生 session fork；
- 文件回滚；
- 分支摘要；
- 带审批的副作用重放。

### 暂缓原因

- 需要 session tree 数据结构；
- 需要分支身份、来源、权限；
- 需要明确工具副作用不能复制；
- 当前线性事件流和 BFF 账单都按 session/turn 设计，改造成本高。

工作量：**XL**，本阶段不排期。

### 评估结果（R17）

详细评估见 `docs/session-fork-rewind-evaluation.md`。结论：

- 不做虚拟分支（读写路径全要理解父前缀合并）；
- 不做可写 fork（工具副作用/台账/账单/审批无法安全复制）；
- 如果产品需要对照阅读，先做**独立 session 的只读快照**：复制 message + 问题历史，
  不复制工具事件/台账/账单，标记 `readOnly`，服务端所有写入口返回 `409 SESSION_READ_ONLY`；
- 第一阶段只落 Agent 本地 session API，不扩 BFF；cloud 用同一 `SessionStorePort`，
  快照就是普通事件行，不需要新表。

本次只完成评估，没有生产代码变更；不改变测试基线（2038 / 3 skipped）。

---

## 6. 不吸收的部分

| 设计 | 原因 |
|---|---|
| Claude/Codex/Pi 多引擎 parity | jujin 只有一套 harness |
| 原生 SDK 的 compact / yield / MCP 细节 | 与当前 OpenAI Chat Completions 客户端不匹配 |
| 通用模板引擎 | section + Markdown 已足够 |
| 自动 replay 原始用户请求 | 会重复工具副作用 |
| 会话中途增删工具 | 破坏缓存与可预测性 |

---

## 7. 提交与护栏

每个阶段必须：

```text
1. 写清目标状态和失败状态
2. 先加结构/负例测试
3. 跑完整 mvn -o clean -DskipFrontend=true verify
4. 真实会话 SSE 冒烟（涉及 HTTP/流式时）
5. 清理测试数据/schema
6. 更新 AGENTS.md、docs/refactor-state.md、CHANGELOG.md
7. 不把实验路径注册进生产装配
```

建议提交拆分：

```text
refactor: 固定工具可见面
feat: 上下文重建状态
fix: 输入接纳语义与负例
feat: 会话级用户问题
```

---

## 8. 一句话

```text
先固定工具表，
再让上下文失败可重建，
然后明确输入接纳结果，
最后才考虑问题和分支。
```

P0–P2 已落地；P3 只读 fork/rewind 已完成方案评估，暂不排期实现。
