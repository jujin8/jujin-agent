package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.AnalystRole;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 角色英文身份只有一个来源：RoleSpec.identity。
 *
 * <p>提示词正文用 {@code {{identity}}} 占位，由 render 从 RoleCatalog 注入；
 * 这里逐个走真实 prompt 资源，防止某个 prompt 又写回硬编码身份。
 */
class RolePromptIdentityTest {

    @Test
    void analystPromptsUseCatalogIdentity() {
        for (var role : RoleCatalog.STANDARD.analysts()) {
            String prompt = AnalystPrompts.forRole(role.id(), Market.CN, "value");
            assertTrue(prompt.contains(RoleCatalog.STANDARD.identity(role.id())),
                role.id() + " 的提示词没有使用 RoleCatalog identity");
        }
    }

    @Test
    void managerAndDecisionPromptsUseCatalogIdentity() {
        assertTrue(ManagerPrompt.manager(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("manager")));
        assertTrue(AgentPrompts.pmAgentSystem(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("pm")));
        assertTrue(DiagnosisPrompts.pm(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("pm")));
        assertTrue(DiagnosisPrompts.plan(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("plan")));
        assertTrue(DiagnosisPrompts.trader(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("trader")));
    }

    @Test
    void debateAndExtractorPromptsUseCatalogIdentity() {
        assertTrue(DebatePrompts.bullBear("bullish", Market.CN)
            .contains(RoleCatalog.STANDARD.identity("debate_bull")));
        assertTrue(DebatePrompts.bullBear("bearish", Market.CN)
            .contains(RoleCatalog.STANDARD.identity("debate_bear")));
        assertTrue(DebatePrompts.neutral(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("debate_neutral")));
        assertTrue(DebatePrompts.observer(Market.CN)
            .contains(RoleCatalog.STANDARD.identity("observer")));
        assertTrue(DebatePrompts.risk("aggressive", Market.CN)
            .contains(RoleCatalog.STANDARD.identity("risk_aggressive")));
        assertTrue(DebatePrompts.risk("conservative", Market.CN)
            .contains(RoleCatalog.STANDARD.identity("risk_conservative")));
        assertTrue(DebatePrompts.risk("neutral", Market.CN)
            .contains(RoleCatalog.STANDARD.identity("risk_neutral")));
        assertTrue(AnalystPrompts.catalyst()
            .contains(RoleCatalog.STANDARD.identity("stage_catalyst")));
        assertTrue(AnalystPrompts.assumptions()
            .contains(RoleCatalog.STANDARD.identity("assumptions")));
    }

    @Test
    void analystPromptsDoNotAdvertiseUnavailableTools() {
        for (var role : RoleCatalog.STANDARD.analysts()) {
            String prompt = AnalystPrompts.forRole(role.id(), Market.CN, "value");
            assertFalseContainsTool(prompt, role.id());
        }
        assertFalseContainsTool(AnalystPrompts.catalyst(), "stage_catalyst");
        assertFalseContainsTool(AnalystPrompts.assumptions(), "assumptions");
    }

    private static void assertFalseContainsTool(String prompt, String role) {
        for (String tool : java.util.List.of("searchRegulation", "checkLockup", "search_news")) {
            org.junit.jupiter.api.Assertions.assertFalse(prompt.contains(tool),
                role + " 的提示词不应要求不可调用的工具: " + tool);
        }
    }

    @Test
    void technicalIdentityMatchesTheRenamedRole() {
        String prompt = AnalystPrompts.forRole(AnalystRole.TECHNICAL, Market.CN, "value");
        assertTrue(prompt.contains("You are a professional technical analyst."));
    }
}
