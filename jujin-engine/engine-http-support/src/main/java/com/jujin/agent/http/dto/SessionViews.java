package com.jujin.agent.http.dto;

import java.util.List;

/**
 * 会话控制端点的响应 DTO —— 停止/继续/补充/归档/恢复/永久删除/会话级授权。
 *
 * <p>这几条都是**状态动作**，共同点是"必须说清现在处于什么状态"：
 * <ul>
 *   <li>停止后队列是**暂停**的，不会自动续跑；</li>
 *   <li>补充投递有四种归宿（steered/queued/turn/unknown），客户端不能靠猜；</li>
 *   <li>归档/删除的失败分支各自带一个稳定的 `code`，成功分支才带结果字段。</li>
 * </ul>
 *
 * <p>成功与失败共用同一外壳：失败时结果字段为 null、`code` 说明原因。
 * 这与框架错误体（`{error,code}`）不同 —— 这些端点返回的是**动作回执**，不是错误。
 */
public final class SessionViews {

    private SessionViews() {}

    /** `POST /api/sessions/{id}/interrupt`：已请求中止；`wasRunning` 说明当时是否真在跑。 */
    public record Interrupted(String sessionId, boolean requested, boolean wasRunning,
                              boolean queuePaused) {}

    /** `POST /api/sessions/{id}/continue`：解除暂停并继续消费队列。 */
    public record Continued(String sessionId, boolean resumed, int queued) {}

    /**
     * `POST /api/sessions/{id}/steer`：运行中补充一句。
     *
     * <p>`mode`：steered（已进本轮邮箱）/ queued（转排队，带 `position`）/
     * turn（会话空闲，当成新一轮）/ unknown（结果不可确认，禁止自动重发）/
     * rejected（没送达，400 或 429；`retryable` 区分"改内容再发"与"稍后重试"）。
     */
    public record Steered(String sessionId, String mode, String steerId, Integer position,
                          String reason, boolean retryable, String error) {}

    /** `POST /api/sessions/{id}/approvals`：授予/撤销会话级工具授权。 */
    public record ToolGrant(String sessionId, String tool, boolean granted,
                            List<String> grantedTools) {}

    /** `DELETE /api/chat/session`：归档回执（成功时给可写的新会话 id）。 */
    public record Archived(Boolean success, Boolean archived, Boolean alreadyArchived,
                           String sessionId, String nextSessionId, Integer messageCount,
                           Integer queued, String reason, String code) {}

    /** `POST /api/chat/session/restore`：恢复回执。 */
    public record Restored(Boolean success, Boolean restored, Boolean alreadyVisible,
                           String sessionId, String reason, String code) {}

    /** `DELETE /api/chat/session/permanent`：永久删除回执（不可恢复）。 */
    public record Purged(Boolean success, Boolean purged, String sessionId,
                         Integer messageCount, Integer queued, String reason, String code) {}
}
