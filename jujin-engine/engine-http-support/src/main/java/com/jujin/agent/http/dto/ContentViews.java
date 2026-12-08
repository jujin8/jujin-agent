package com.jujin.agent.http.dto;

import java.util.List;

/**
 * 内容索引维护端点的响应 DTO —— 索引修复历史。
 *
 * <p>修复记录回答"系统自动改过什么"：哪次运行、动了哪只票的哪个 key、
 * 改完还剩多少问题。`remainingIssues` 是**修复后**的剩余数，不是修复前的。
 */
public final class ContentViews {

    private ContentViews() {}

    /** `GET /api/content-index/repairs`：一页修复记录 + 可用的动作码。 */
    public record RepairList(String account, int total, int limit, int offset,
                             List<String> codes, int count, List<RepairRow> repairs) {}

    /** 一条修复记录。 */
    public record RepairRow(String runId, String at, String code, String key,
                            String detail, int remainingIssues) {}
}
