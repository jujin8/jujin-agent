package com.jujin.agent.http.dto;

import java.util.List;
import java.util.Map;

/**
 * 目录端点的响应 DTO —— 角色（分析师）与能力（agent 会什么）。
 *
 * <p>为什么这两组放在一起：它们都是**声明**而不是运行结果，客户端用它们渲染"有哪些角色 /
 * 哪些工具"，不参与执行。声明一旦和实现漂移，界面就会展示不存在的工具。
 *
 * <p>能力清单里的 `schema` 是工具参数 JSON Schema 原文 —— 它本身就是一个 schema，
 * 不再往里套第二层定义。
 */
public final class CatalogViews {

    private CatalogViews() {}

    // ── 角色 ────────────────────────────────────────────────

    public record RoleList(List<Role> roles, int count) {}

    /** 一个分析师角色。`agentAccess`/`kind` 是小写枚举名。 */
    public record Role(String id, String label, String responsibility, String identity,
                       List<String> markets, String agentAccess, String kind) {}

    // ── 能力 ────────────────────────────────────────────────

    /** `GET /api/abilities`：能力 + 每个能力的工具摘要 + 需要审批的工具总表。 */
    public record AbilityList(List<Ability> abilities, int abilityCount, int toolCount,
                              List<String> approvalRequired) {}

    /** 一个能力（按领域分组的工具集合）。 */
    public record Ability(String id, String name, String description, String whenToUse,
                          List<Tool> tools, int toolCount) {}

    /** 工具摘要（列表视角）：不塞参数 schema，避免整页载荷膨胀。 */
    public record Tool(String name, String description, String whenToUse,
                       String sensitivity, boolean mayNeedApproval) {}

    /** `GET /api/abilities/{id}/tools`：单个能力的工具明细（含参数 schema）。 */
    public record AbilityDetail(String id, String name, String description,
                                List<ToolDetail> tools) {}

    /** 工具明细；`schema` 是参数 JSON Schema 原文。 */
    public record ToolDetail(String name, String description, String sensitivity,
                             Map<String, Object> schema) {}
}
