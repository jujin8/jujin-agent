package com.jujin.agent.assess.core;

import com.jujin.agent.runtime.naming.NamingRules;
import com.jujin.agent.storage.Market;

import java.util.Objects;
import java.util.Set;

/**
 * 一个角色的规范定义。
 *
 * <p>它是 {@link RoleCatalog} 的元素，只描述"这个角色是什么"：稳定 ID、展示标签、
 * 一句话职责、提示词入口、AgentView 英文身份、可用市场和 Agent 可咨询性。
 * 提示词正文仍在 render 层，这里只保存 {@code promptId} 指针，避免把展示元数据
 * 变成提示词装配逻辑。
 */
public record RoleSpec(
        String id,
        String label,
        String responsibility,
        String promptId,
        String identity,
        Set<Market> markets,
        AgentAccess agentAccess,
        RoleKind kind,
        int order,
        boolean agentVisible) {

    public RoleSpec {
        Objects.requireNonNull(id, "role.id");
        Objects.requireNonNull(label, "role.label");
        Objects.requireNonNull(responsibility, "role.responsibility");
        Objects.requireNonNull(promptId, "role.promptId");
        Objects.requireNonNull(identity, "role.identity");
        Objects.requireNonNull(markets, "role.markets");
        Objects.requireNonNull(agentAccess, "role.agentAccess");
        Objects.requireNonNull(kind, "role.kind");
        markets = Set.copyOf(markets);
        if (markets.isEmpty()) {
            throw new IllegalArgumentException("角色 markets 不得为空: " + id);
        }
        NamingRules.requireActorName(id);
        if (label.isBlank() || responsibility.isBlank() || promptId.isBlank() || identity.isBlank()) {
            throw new IllegalArgumentException("角色字段不得为空: " + id);
        }
        if (order < 0) {
            throw new IllegalArgumentException("角色 order 必须 >= 0: " + id);
        }
        if (kind == RoleKind.ANALYST && !id.startsWith("analyst_")) {
            throw new IllegalArgumentException("分析师角色必须以 analyst_ 开头: " + id);
        }
    }

    public boolean isAnalyst() {
        return kind == RoleKind.ANALYST;
    }

    public boolean supportsMarket(Market market) {
        return markets.contains(market);
    }

    public boolean agentConsultable() {
        return agentAccess == AgentAccess.CONSULT;
    }
}
