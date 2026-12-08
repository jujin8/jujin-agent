# 会话 fork / rewind 只读方案评估（P3）

> 状态：评估完成（2026-11-16，R17）；**不排期实现**
> 目标：判断“从某条 assistant 消息创建只读对照分支”是否值得做，以及如果做，
> 应选哪种数据模型。本文档只做评估，不改生产代码。

## 1. 结论先行

**推荐：暂不实现完整 fork；如果产品确实需要“对照阅读”，先做独立 session 的
只读快照（materialized read-only snapshot），不要做虚拟分支或可写 fork。**

```text
从源会话的某条 assistant 消息切出一个新 session
→ 只复制对话文本/引用/问题历史
→ 不复制工具调用、工具台账、副作用、账单、队列
→ 新 session 标记 readOnly，禁止发送/插话/审批/答题
→ 保留 parentSessionId + cutSeq 作为来源
```

理由：

1. 当前会话是**线性事件流 + 每会话独立目录**，没有 tree、parent、branch 元数据；
2. 虚拟分支会让所有读取方（历史、SSE、搜索、BFF、CLI）都要理解“合并父前缀”，
   改一处漏一处；
3. 可写 fork 会复制“已经产生副作用的轮次”，继续执行时无法区分哪些结论/动作已经发生，
   风险和改造成本都远高于只读对照；
4. 只读快照是普通 session，现有的 `SessionStore`、`SessionHub`、历史 API、前端展示都能复用，
   只需要新增创建动作和 readOnly 写闸。

## 2. 当前事实（评估依据）

### 2.1 存储是线性的

`jujin-agent-session/SessionStore`：

- 每个账户/会话一个目录，`events.jsonl` 一行一个 `EventProtocol.Envelope`；
- seq **属于会话**，由 `SessionStore` 分配，SSE 用 `after=seq` 续传；
- `SessionStore.Meta` 只有 `sessionId/title/createdAt/updatedAt/visible/turnState/eventCount`；
- `SessionStorePort` 没有 parent/branch/readOnly 方法；
- `sessions(accountId)` 扫描账户目录，天然只列“存在的会话”。

### 2.2 所有输入路径都假设会话可写

- `TurnFactory.runInteractive` / `submitInteractive` / `steer` / `resumeQueue`；
- `ChatHandlers` 固定使用 `Sessions.main()`，没有分支参数；
- `ChatStreamHandlers` 接受 body 里的 `sessionId`，但只检查 `SESSION_BUSY`；
- `SessionHandlers` 的 `Continue`、审批、问题回答都直接写当前 session；
- `BFF /v1/chat` 只按 agent JWT + sessionId 转发，没有分支概念；
- 账单按 `turnId` 记，分支创建不会产生账单。

### 2.3 已有可复用的读路径

- `GET /api/sessions/{id}/events`（SSE 回放 + 直播）；
- `GET /api/chat/history`（message 事件投影）；
- `SessionHub` 的先回放再直播；
- 前端 `ChatView` / TUI 都消费同一套事件。

这意味着“只读分支”不需要新的读取协议；难点在**创建时复制什么**和**写闸放在哪**。

## 3. 三种候选方案

| 方案 | 数据形态 | 优点 | 代价/风险 | 结论 |
|---|---|---|---|---|
| A. 虚拟分支 | 只存 `parentSessionId + cutSeq`，读取时合并父事件 | 零复制、天然跟随父更新 | 所有读取方都要合并；SSE/seq/历史/搜索/BFF/CLI 全改；父删除/压缩/归档语义复杂 | 不推荐 |
| B. 只读快照 | 新建普通 session，复制到 cut 的 message/问题事件，标记 readOnly | 现有读路径原样复用；分支独立、可回放；改动集中 | 有存储复制；必须做写闸；只读语义要贯穿列表/前端 | **推荐（若做）** |
| C. 可写 fork | 复制完整事件前缀，允许继续跑 | 最接近原生 fork | 工具副作用/工具台账/审批/账单/上下文摘要全部需要分支语义；无法安全重放 | 暂不做，XL |

### 3.1 为什么不做虚拟分支

虚拟分支看起来“没有复制”，但把复杂度转移到了每个读者：

```text
history → parent.events[0..cutSeq] + branch.events
SSE     → 两个 seq 空间如何续传
search  → 同一条消息出现在两个会话
BFF     → 分支和父会话的账单/权限/列表
```

当前 `SessionStorePort` 没有“事件来源”概念，任何一处漏改都会出现“读到一半父会话变了”
或“seq 重置导致客户端漏事件”。快照复制一次，之后所有路径都回到现有线性模型。

## 4. 推荐设计：只读快照

### 4.1 创建入口

```http
POST /api/sessions/{sourceSessionId}/branches
Content-Type: application/json

{
  "fromSeq": 123,
  "title": "对照：估值口径"
}
```

规则：

- `fromSeq` 必须指向源会话中一条**可用的 assistant message**；
- 只允许账号自己的会话；
- 新 `sessionId = "b_" + UUID`；
- 分支只允许一层（分支的分支暂不允许），避免 tree 语义；
- 源会话可以继续增长，快照不再跟随；
- 创建失败不产生半成品会话。

### 4.2 复制内容（白名单）

只复制：

```text
message（user/assistant，保留文本、citations、stop/kind/usable）
question_requested / question_answered / question_withdrawn（只读历史展示）
```

不复制：

```text
tool_started / tool_finished / tool_ledger / evidence
steer_applied / steer_queued / steer_dropped
context_compressed / context_digest / context_rebuild
turn_state / finished / model_delta / assistant_status
队列、审批授权、账单、pending bill
```

关键语义：

- **工具副作用不复制**：不在分支里重新执行工具，也不把旧工具原文塞回上下文；
- **工具台账不复制**：旧 `[E#]` 由 message.citations 保留可读来源，但分支没有原始台账；
  只读视图只展示，不交给模型；
- **问题只读**：复制问题历史是为了阅读；分支上 answer/withdraw 一律 409；
- **时间戳保留原值**，但 seq 在新 session 内从 1 重新分配，保证 SSE 单调；
- **账单不复制**：分支创建没有模型调用，没有 `turn_bill`。

### 4.3 分支标记

建议在分支事件流的第一条写 `branch_created`：

```json
{
  "branchId": "b_...",
  "parentSessionId": "main",
  "cutSeq": 123,
  "parentTurnId": "t_...",
  "createdAt": 1760000000000,
  "readOnly": true
}
```

同时把 `readOnly` 投影到列表/详情读模型。**不要只靠事件判断写闸**：
写路径需要一个显式的 `readOnly` 检查，否则新端点很容易漏。

建议给 `SessionStorePort` 增加只读查询（或让 `SessionStore.Meta` 多一个 `readOnly` 字段）：

```text
boolean readOnly(accountId, sessionId)
```

`meta.json` 可以缓存该标志，但 `branch_created` 仍是事实源；启动/读取时以事件为准。

### 4.4 写闸

只读分支必须拒绝所有改变会话状态的入口，并返回结构化原因：

```text
409 SESSION_READ_ONLY
```

至少覆盖：

- `TurnFactory.runInteractive` / `submitInteractive`（`/api/chat`、`/api/chat/async`、BFF 流）；
- `steer` / `continue` / `interrupt`（可返回 409 或 202 with no-op，但必须说清）；
- 审批回答；
- 问题回答/撤回；
- `AnswerQuestion` 的 `continue=true`；
- 队列恢复。

UI 只是第二道防线：发送框、steer、审批按钮、问题回答按钮在分支上禁用/隐藏；
服务端拒绝才是保证。

### 4.5 API 与 UI

新增：

```text
POST /api/sessions/{id}/branches         创建只读快照
GET  /api/sessions/{id}/branches         列出来源会话的分支（可选）
GET  /api/sessions                         列表项增加 readOnly/parentSessionId/cutSeq
```

前端：

- 会话列表显示“只读对照”徽标；
- 打开分支显示明显 banner；
- 消息区正常展示，输入框/发送/steer/审批/问题操作禁用；
- 不提供“从分支继续”按钮（否则用户会以为可写）。

TUI 可以先只显示事件；分支创建/打开不是第一阶段必须。

### 4.6 BFF / cloud 边界

- 第一阶段只在 **Agent 的本地会话 API** 做，BFF 不新增分支代理；
- cloud 的 `PostgresSessionStore` 与本地共用 `SessionStorePort`，只要提供同样的
  `readOnly`/分支快照写入即可，不需要新表（快照就是普通事件行）；
- 如果 App 需要通过 BFF 创建/打开分支，再单独加受用户 JWT 保护的 BFF 路由；
  不要让 BFF 直接暴露 Agent 内部 session id 语义。

## 5. 一致性与安全审计

| 问题 | 结论 |
|---|---|
| 分支里的 assistant 结论引用了旧工具证据 | 只读展示；不把分支交给模型；工具台账不复制 |
| 原会话已经执行过 `save_report` / 记忆写入 | 分支不复制工具事件、不重放；UI 明确“历史快照” |
| 分支上的 pending question 能回答吗 | 不能；复制只为阅读，answer/withdraw 返回 409 |
| 分支会重复计费吗 | 不会；创建分支不调用模型，没有 turn/bill |
| 父会话归档/删除后分支还在吗 | 快照独立；父来源 ID 保留但可不存在 |
| 分支能再 fork 吗 | 第一阶段禁止，保持一层，避免 tree/清理问题 |
| 跨账户能 fork 吗 | 不能；只允许同账户 |
| 事件 seq 会不会和父会话冲突 | 不会；新 session 独立 seq |
| 原 `[E#]` 标记 | citations 随 message 复制；没有台账时只读展示，不送模型 |
| 用户把分支当可写会话重发 | 服务端 409 `SESSION_READ_ONLY`，不能只靠 UI |

## 6. 若批准实现，建议拆分

### Phase 1：只读快照（建议 M）

1. `SessionStorePort` 增加 readOnly 查询/分支元数据；
2. `BranchSnapshotService`：校验 cutSeq、复制白名单事件、写 `branch_created`；
3. `POST/GET` branches 路由 + `ListSessions` 字段；
4. 所有写入口 readOnly 负例（chat/steer/continue/approval/question）；
5. 前端只读 banner/禁用输入；
6. 真机验证：创建、刷新、回放、尝试写入被拒。

### Phase 2：BFF/cloud（S–M）

- BFF 用户 JWT → 账户校验 → Agent branches；
- cloud 事件存储的 snapshot 写入；
- 列表/详情映射。

### Phase 3：可写 fork（XL，不排期）

如果将来要做，必须先解决：

- 工具台账/副作用身份；
- 账单归属（父子会话、turnId）；
- 审批授权是否继承；
- 分支写入后的合并/回滚；
- 多副本并发。

在这些问题解决前，**不要把只读快照偷偷升级成可写分支**。

## 7. 最终建议

- 本次只完成评估，**不写生产代码**；
- 完整 fork / rewind / 文件回滚暂不做；
- 如果产品真正需要对照阅读，按 Phase 1 做只读快照，并把写闸放在服务端；
- 如果只是想“重看某条回答”，现有事件流回放 + 消息定位已足够，不必为此引入 session tree。

## 8. 相关代码入口

```text
jujin-agent-session/.../SessionStore.java         线性事件流、Meta、sessions()
jujin-agent-session/.../SessionStorePort.java     需要新增 readOnly/branch 能力
jujin-agent-harness/.../TurnRunner.java           输入/队列写入口
jujin-agent-harness/.../TurnFactory.java          run/steer/continue 写入口
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/ChatHandlers.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/ChatStreamHandlers.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/SessionLifecycleHandlers.java
jujin-bff/.../chat/ChatProxyHandler.java
```
