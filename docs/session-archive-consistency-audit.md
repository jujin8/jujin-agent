# 会话删除与归档一致性审计（P4）

> 状态：已完成（2026-11-16，R18）
> 范围：本地 Agent 的会话清空/归档、历史读取、运行中/排队状态；cloud 事件保留归档
> 只做边界说明，不改变其语义。

## 1. 结论

**“删除会话”实际是归档，不是物理删除。** 这一点本身是刻意设计：事件流是回放与
复盘的唯一依据，删掉就无法解释“当时为什么这么判断”。

本次审计发现并修复了四处不一致：

1. Web 的“清空”只清浏览器内存，没有调用归档 API；刷新后历史又回来；
2. `/api/chat/history` 不检查 `visible`，归档会话仍被当作普通历史返回；
3. 运行中或还有排队输入的会话可以被归档，结果是一个用户看不见、后台却仍在写
   （或还能继续跑）的对象；
4. 归档固定 id `main` 后，后续 `/api/chat` 仍写 `main`，新消息会进入已归档会话，
   普通历史永远看不到（必须在归档响应里给客户端一个可写的新 sessionId）。

最终契约：

```text
DELETE /api/chat/session
  = 归档（visible=false）
  ≠ 物理删除

默认历史不返回归档会话
includeArchived=true 才返回（管理/恢复场景）

运行中 → 409 SESSION_RUNNING
有排队输入 → 409 SESSION_QUEUED

归档成功 → nextSessionId（客户端后续发送使用）
```

`/api/chat` 和 `/api/chat/async` 接受显式 `sessionId`；省略才落到 `main`。
归档响应返回新 id，避免固定 `main` 原地复活或把下一条消息写进归档。

## 2. 当前实现事实

### 2.1 本地 SessionStore

- 会话目录 + `events.jsonl` + `meta.json` + `queue.json`；
- `setVisible(account, session, false)` 只改 `meta.json`，不删事件；
- `exists` 仍为 true，`messages()` 仍可读；
- `sessions()` 会列出所有存在的会话，包括 `visible=false`；
- `live` 由内存心跳判断；`loadQueue` 读取待跑输入。

### 2.2 cloud

- `PostgresSessionStore.setVisible` 写 `cloud_session.meta.visible`，同样不删事件；
- `CloudSessionArchiver` 是**事件保留归档**（旧月分区复制到
  `cloud_session_event_archive` 后删除在线分区），不是用户点击“清空”的会话归档；
- 两者不是同一个“archive”，不能互相替代，也不能把一个的语义套到另一个上。

### 2.3 之前的读取路径

`ChatHandlers.GetHistory` 遍历 `sessions(userId)` 时没有检查 `meta.visible()`，
所以归档 session 仍出现在 `/api/chat/history`，前端 `loadHistory()` 会重新加载它。
`visible` 只在 `/api/sessions` 的列表字段里可见，普通历史没有使用。

## 3. 修复内容

### 3.1 历史默认隐藏归档

`GET /api/chat/history`：

- 默认跳过 `visible=false`；
- `?includeArchived=true` 时保留（用于管理/恢复）；
- 每条 session 返回 `visible`，客户端不需要再猜。

### 3.2 清空按钮真正调用归档，并切到新会话

`ChatView.clearHistory()` 现在：

1. 调 `DELETE /api/chat/session?sessionId=...`；
2. 成功后才关闭事件流、清空 pendingQuestion、草稿与本地消息；
3. 使用响应里的 `nextSessionId` 作为下一次发送的 sessionId（`/api/chat` 和
   `/api/chat/async` 接受显式 sessionId，省略才落到 main）；
4. 失败保留原消息并提示，不再出现“界面清空了但服务端还在”的假象；
5. 显示“已归档，已开始新会话”，而不是暗示物理删除。

### 3.3 恢复入口

`POST /api/chat/session/restore?sessionId=...`：

- 只把 `visible` 改回 true，不重写/复制事件；
- 不存在返回 404；
- 已可见幂等返回 200 + `alreadyVisible=true`；
- 写入后回读 `visible`，失败返回 `RESTORE_FAILED`；
- 本地与 cloud internal 路由同步；BFF 仍不新增会话管理代理。

Web ChatView 增加“归档箱”，列出 `visible=false` 会话并恢复；恢复后切换 session 并
重新加载历史与待答问题。

### 3.4 运行中/排队中拒绝归档

`ClearSession` 在写 `visible=false` 前检查：

- `live(..., LIVE_STALE_MS)` → `409 SESSION_RUNNING`；
- `loadQueue(...).items()` 非空 → `409 SESSION_QUEUED`，并返回条数；
- 两次检查都在归档写之前，拒绝时不改可见性；
- 归档写入后再读 `visible` 校验，避免 `setVisible` 静默失败却回 200。

归档是幂等的：已归档再调用返回 200 + `alreadyArchived=true`，不会重复写。

## 4. 明确保留的语义

| 行为 | 为什么 |
|---|---|
| `/api/sessions` 仍列出 `visible=false` 并带字段 | 这是管理/恢复视图，需要看到归档对象；普通历史才是用户默认视图 |
| 归档不删除事件/消息/引用 | 回放、复盘、审计、未来恢复都依赖事件流 |
| 物理删除 | 另有显式的 `DELETE /api/chat/session/permanent`；只允许已归档、无运行/排队、`confirm=true`，见 P6 文档 |
| 恢复入口 | `POST /api/chat/session/restore` 只改可见性，不重写/复制事件 |
| cloud 事件保留归档 | 只处理旧月分区，不等于用户归档；不要用 `CLOUD_ARCHIVE` 清理用户会话 |

## 5. 已知缺口

1. **归档不清理 `queue.json`**：归档仍选择拒绝有排队的会话；只有永久删除才会清队列，
   且必须先归档并显式确认。
2. **运行中判断是心跳快照**：检查后到写入之间仍可能有新一轮启动；服务端写闸不是事务级
   并发保证。需要更强保证时，应把归档与会话租约放在同一临界区。
3. **cloud 归档任务与用户归档同名**：文档/面板文案要写清“事件保留归档”与“会话归档”，
   不能只看 `archive` 这个词。
4. **新 sessionId 只是客户端约定**：归档响应给出 `nextSessionId`，但服务端不会强制
   客户端使用；旧客户端继续写 `main` 会进入已归档会话。跨客户端兼容需要服务端
   在归档 main 时拒绝后续写入，或做显式“新会话”端点。
5. **恢复不等于切回新会话**：恢复旧会话后由客户端显式切换 sessionId；不会自动合并两段历史。

## 6. 测试

```text
ChatSessionArchiveTest
  archivedSessionIsHiddenFromHistoryUnlessRequested
  clearArchivesInsteadOfDeletingAndIsIdempotent
  runningSessionCannotBeArchived
  queuedSessionCannotBeArchived
  archivedSessionCanBeRestored
  restoringMissingSessionIs404
```

覆盖：

- 默认历史不含归档，`includeArchived=true` 含；
- 归档后 `exists`/消息仍在，第二次归档幂等；
- 运行中拒绝且不改可见性；
- 排队中拒绝且不改可见性。

前端 `npm run build` 通过。

## 7. 相关文件

```text
jujin-engine/engine-http-support/src/main/java/com/jujin/agent/http/handler/ChatHandlers.java
jujin-webui/src/views/ChatView.vue
jujin-agent-session/.../SessionStore.java
jujin-cloud-core/.../store/PostgresSessionStore.java
jujin-cloud-core/.../CloudSessionArchiver.java
```
