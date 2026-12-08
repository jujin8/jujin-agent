# 会话归档永久删除（P6）

> 状态：已完成（2026-11-16，R20）
> 入口：`DELETE /api/chat/session/permanent`
> 原则：永久删除是**显式、不可恢复、只针对已归档会话**的危险操作。

## 1. 入口

```http
DELETE /api/chat/session/permanent?sessionId=<id>&confirm=true
```

必须同时满足：

| 检查 | 失败返回 |
|---|---|
| 显式 `sessionId`（不允许默认 main） | `400 INVALID_REQUEST` |
| `confirm=true` | `400 CONFIRM_REQUIRED` |
| 会话存在 | `404 SESSION_NOT_FOUND` |
| 已归档（`visible=false`） | `409 SESSION_NOT_ARCHIVED` |
| 无运行中轮次 | `409 SESSION_RUNNING` |
| 无排队输入 | `409 SESSION_QUEUED` |

全部通过才调用存储删除。任一步失败都**不改**可见性或数据。

## 2. 删除范围

### 本地 `SessionStore`

删除整个会话目录：

```text
events.jsonl
meta.json
queue.json
```

并清掉进程内缓存：

```text
seenSeq / seqCounter / live / progress
```

### cloud `PostgresSessionStore`

必须同时清掉：

```text
cloud_session_event_YYYYMM（该会话所在月分区）
cloud_session_event（旧基表）
cloud_session_event_archive（旧月分区归档）
cloud_session_event_month（分区裁剪索引）
cloud_session（会话行）
```

只删在线表会留下“永久删除后还能从归档表读到”的假删除，所以归档表必须一起清。

### 会话级附属状态

删除成功后，handler 还会清理：

```text
ApprovalGrants（会话级工具授权）
SteerMailbox（残留插话）
TurnQueue（队列及 paused 状态）
```

queued/running 检查是前置条件；这里的清理是防止检查之后残留空状态/极端并发。

## 3. UI

ChatView 的“归档箱”每个归档会话增加“永久删除”：

- 浏览器二次确认，明确写出“事件、消息、队列和授权都会删除，且不可恢复”；
- 调永久删除 API；
- 成功从归档箱移除；失败保留条目并显示原因；
- 只有归档箱（`visible=false`）里才提供该按钮。

## 4. 测试

```text
SessionPurgeTest
  purgeRemovesEverythingAndIsReported
  purgeUnknownSessionReturnsFalse

CloudStorageAdaptersTest.sessionPurgeRemovesOnlineEventsAndSessionRow

ChatSessionArchiveTest
  archivedSessionCanBePermanentlyDeletedWithConfirmation
  permanentDeleteRequiresConfirmAndArchivedState
```

覆盖：拒绝未确认/未归档、运行/排队检查、本地目录删除、cloud 在线事件与会话行删除、
授权/插话/队列清理、重复删除返回 false。

## 5. 已知边界

- 永久删除没有回收站；“归档”才是可恢复路径；
- 没有批量删除/保留策略 API，避免一次误操作清空大量历史；
- cloud 的 `cloud_turn_queue`/`cloud_steer_state` 在正常路径由前置检查与显式 clear 清理；
  多副本并发下仍需会话租约才能做到事务级强一致；
- 删除是不可逆的，日志只记录 account/session/消息数，不记录被删正文。

## 6. 相关文件

```text
jujin-agent-session/.../SessionStorePort.java
jujin-agent-session/.../SessionStore.java
jujin-cloud-core/.../store/PostgresSessionStore.java
jujin-agent-harness/.../loop/TurnQueue.java
jujin-cloud-core/.../store/PostgresTurnQueueBackend.java
jujin-cloud-core/.../store/PostgresSteerMailboxBackend.java
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/ChatHandlers.java
jujin-webui/src/views/ChatView.vue
```
