package com.jujin.agent.assess.core;

/**
 * AgentView 的角色展示视图。
 *
 * <p>与 {@link RoleSpec} 分开：Spec 是注册/校验用的规范，View 只暴露展示需要的字段，
 * 后续加内部字段（prompt 文件、排序权重等）不必改变前端契约。
 */
public record RoleView(
        String id,
        String label,
        String responsibility,
        String identity,
        java.util.List<String> markets,
        String agentAccess,
        String kind) {

    public static RoleView from(RoleSpec spec) {
        return new RoleView(spec.id(), spec.label(), spec.responsibility(),
            spec.identity(),
            spec.markets().stream().map(Enum::name).toList(),
            spec.agentAccess().name().toLowerCase(java.util.Locale.ROOT),
            spec.kind().name().toLowerCase(java.util.Locale.ROOT));
    }
}
