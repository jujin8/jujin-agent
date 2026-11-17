package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import com.jujin.agent.storage.Market;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoleCatalogTest {

    @Test
    void standardCatalogKeepsTheSevenAnalystRoles() {
        var ids = RoleCatalog.STANDARD.analysts().stream().map(RoleSpec::id).toList();
        assertEquals(List.of(
            AnalystRole.TECHNICAL, AnalystRole.FUNDAMENTALS, AnalystRole.SENTIMENT,
            AnalystRole.NEWS, AnalystRole.POLICY, AnalystRole.LOCKUP, AnalystRole.HOT_MONEY), ids);
        assertEquals(7, RoleCatalog.STANDARD.analystRoster().analysts().size());
    }

    @Test
    void catalogContainsActorsButNotDagStages() {
        assertTrue(RoleCatalog.STANDARD.find("pm").isPresent());
        assertTrue(RoleCatalog.STANDARD.find("manager").isPresent());
        assertTrue(RoleCatalog.STANDARD.find("risk_aggressive").isPresent());
        assertTrue(RoleCatalog.STANDARD.find("risk_neutral").isPresent());
        assertTrue(RoleCatalog.STANDARD.find("stage_catalyst").isPresent());
        assertFalse(RoleCatalog.STANDARD.find("collect").isPresent());
        assertFalse(RoleCatalog.STANDARD.find("quality_gate").isPresent());
    }

    @Test
    void visibleViewsHaveDisplayMetadata() {
        var views = RoleCatalog.STANDARD.visible().stream().map(RoleView::from).toList();
        assertFalse(views.isEmpty());
        for (var view : views) {
            assertFalse(view.label().isBlank(), view.id());
            assertFalse(view.responsibility().isBlank(), view.id());
            assertFalse(view.identity().isBlank(), view.id());
            assertEquals(view.kind(), view.kind().toLowerCase(), view.id());
            assertFalse(view.markets().isEmpty(), view.id());
            assertFalse(view.agentAccess().isBlank(), view.id());
        }
    }

    @Test
    void marketScopeAndAgentAccessComeFromTheCatalog() {
        assertEquals(4, RoleCatalog.STANDARD.analystsFor(Market.US).size(),
            "技术面、基本面、情绪、新闻支持美股");
        assertEquals(7, RoleCatalog.STANDARD.analystsFor(Market.CN).size());
        assertEquals(7, RoleCatalog.STANDARD.agentConsultable().size(),
            "只有七位分析师可由 Agent PM 直接咨询");
        assertEquals(AgentAccess.NONE, RoleCatalog.STANDARD.find("pm").orElseThrow().agentAccess());
    }

    @Test
    void analystIdsAreValidatedAgainstTheCatalog() {
        RoleCatalog.STANDARD.validateAnalystRole(AnalystRole.TECHNICAL);
        assertThrows(IllegalArgumentException.class,
            () -> RoleCatalog.STANDARD.validateAnalystRole("analyst_unknown"));
        assertThrows(IllegalArgumentException.class,
            () -> RoleCatalog.STANDARD.validateAnalystRole("role_market"));
        assertThrows(IllegalArgumentException.class,
            () -> RoleCatalog.STANDARD.validateAnalystRole("analystTechnical"));
    }

    @Test
    void roleSpecRejectsAnalystWithWrongPrefix() {
        assertThrows(IllegalArgumentException.class, () -> new RoleSpec(
            "risk_technical", "技术面", "职责", "prompt", "identity",
            Set.of(Market.CN), AgentAccess.CONSULT, RoleKind.ANALYST, 999, true));
    }

    @Test
    void duplicateIdAndOrderAreRejected() {
        var a = new RoleSpec("manager", "经理", "职责", "prompt", "identity",
            Set.of(Market.CN), AgentAccess.NONE, RoleKind.MANAGER, 1, true);
        assertThrows(IllegalArgumentException.class,
            () -> new RoleCatalog(List.of(a, a)));
        var b = new RoleSpec("pm", "决策", "职责", "prompt", "identity",
            Set.of(Market.CN), AgentAccess.NONE, RoleKind.DECIDER, 1, true);
        assertThrows(IllegalArgumentException.class,
            () -> new RoleCatalog(List.of(a, b)));
    }
}
