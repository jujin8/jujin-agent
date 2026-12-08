package com.jujin.agent.http.dto;

import java.util.List;
import java.util.Map;

/**
 * 命令端点的响应 DTO —— Web/TUI 按钮与 Agent Tool 共用的那条 CommandBus 的对外面。
 *
 * <p>三件事分得很开：目录（有哪些命令、副作用等级、要不要确认）、执行结果（状态 + 给人和
 * 给机读的两份说明）、审计（谁在什么来源下执行过什么）。混成一个形状会丢掉
 * "这条记录是声明还是执行"的区别。
 *
 * <p>保留 `Map` 的两处是**故意的**：`parametersSchema` 本身就是一段 JSON Schema，
 * `data` 是各命令自定的载荷 —— 给它们定死字段等于给每条命令再写一份契约。
 */
public final class CommandViews {

    private CommandViews() {}

    /** 命令目录。 */
    public record ListResult(List<Descriptor> commands, int count) {}

    /** 一条命令的声明。`sensitivity` / `costTier` 是枚举名（READ/NETWORK/WRITE、FREE/CHEAP/HEAVY）。 */
    public record Descriptor(String id, String label, String description, String whenToUse,
                             Map<String, Object> parametersSchema,
                             String sensitivity, String costTier,
                             boolean idempotent, boolean mayNeedApproval) {}

    /**
     * 执行一次命令的结果。
     *
     * <p>`status` 是 ToolStatus 名：OK/PARTIAL/FAILED/NEEDS_APPROVAL/DENIED ——
     * NEEDS_APPROVAL 与 DENIED 表示**没有执行**，HTTP 层分别映射 409/403。
     */
    public record Ran(String command, String origin, String status, String message,
                      Map<String, Object> data, String detail) {}

    /** 命令审计一页。 */
    public record AuditResult(String account, long total, int limit, int offset, int count,
                              boolean hasMore, long nextOffset, List<AuditRow> audit) {}

    /** 一条审计记录（Web/TUI/Agent 三个来源共用）。 */
    public record AuditRow(String id, String command, String origin, String idempotencyKey,
                           String status, String message, String detail,
                           Map<String, Object> data, String createdAt) {}
}
