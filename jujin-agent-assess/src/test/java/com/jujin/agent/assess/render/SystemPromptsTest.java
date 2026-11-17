package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 提示词装配的**形状**约束 —— 顺序是缓存命中率的开关，不是排版偏好。
 *
 * <p>这些断言钉的是"公共块在前"：一旦有人把角色正文拼到纪律块前面，
 * exact-prefix 缓存的最长公共前缀就归零（当年实测 1–7% 命中率）。
 */
class SystemPromptsTest {

    private static final String BODY = "You are a test analyst.";

    @Test
    void systemPutsTheSharedBlockFirst() {
        String p = SystemPrompts.system(BODY, "llm_summary <=200 chars");
        assertTrue(p.startsWith(PromptRules.JSON_OUT), "纪律块必须在最前（公共前缀）");
        assertEquals(PromptRules.JSON_OUT.length() + 2, p.indexOf(BODY),
            "角色正文应紧接纪律块之后（空行分隔）");
        assertTrue(p.endsWith("Length caps: llm_summary <=200 chars."), p);
    }

    @Test
    void systemWithoutCapsAddsNothing() {
        String p = SystemPrompts.system(BODY);
        assertEquals(PromptRules.JSON_OUT + "\n\n" + BODY, p);
        assertFalse(p.contains("Length caps"));
    }

    /** 用户消息走相反的顺序：正文就是这只股票的上下文，不适配"公共前缀"那套。 */
    @Test
    void userKeepsTheBodyFirst() {
        String p = SystemPrompts.user(BODY, "llm_followup_answer <=300 chars");
        assertTrue(p.startsWith(BODY), "用户消息的正文在前");
        assertTrue(p.endsWith("Length caps: llm_followup_answer <=300 chars."), p);
        assertEquals(BODY.length() + 2, p.indexOf(PromptRules.JSON_OUT),
            "纪律块紧跟在用户消息正文之后（空行分隔）");
    }

    @Test
    void nullBodyIsTreatedAsEmpty() {
        assertEquals(PromptRules.JSON_OUT, SystemPrompts.system(null));
        assertEquals(PromptRules.JSON_OUT, SystemPrompts.user(null));
    }

    // ── 管线里的真实提示词：不只测工具方法，测它到底有没有被用上 ──────────

    @Test
    void diagnosisSystemPromptsGoThroughTheSharedBlock() {
        for (Market m : Market.values()) {
            for (var entry : java.util.Map.of(
                    "plan", DiagnosisPrompts.plan(m),
                    "trader", DiagnosisPrompts.trader(m),
                    "pm", DiagnosisPrompts.pm(m)).entrySet()) {
                assertTrue(entry.getValue().startsWith(PromptRules.JSON_OUT),
                    entry.getKey() + "/" + m + " 的纪律块不在最前");
            }
        }
    }

    /** 所有进入模型的系统提示词都必须经过同一个纪律块，而不是各拼一份。 */
    @Test
    void everySystemPromptUsesTheSharedDisciplineBlock() {
        for (Market m : Market.values()) {
            for (var entry : java.util.Map.of(
                    "analyst", AnalystPrompts.systemFor(com.jujin.agent.assess.core.AnalystRole.TECHNICAL, m, "value"),
                    "plan", DiagnosisPrompts.plan(m),
                    "trader", DiagnosisPrompts.trader(m),
                    "pm", DiagnosisPrompts.pm(m),
                    "manager", ManagerPrompt.manager(m),
                    "debate", DebatePrompts.bullBear("bullish", m),
                    "risk", DebatePrompts.risk("neutral", m),
                    "neutral", DebatePrompts.neutral(m),
                    "observer", DebatePrompts.observer(m),
                    "agent", AgentPrompts.pmAgentSystem(m)).entrySet()) {
                String p = entry.getValue();
                assertTrue(p.startsWith(PromptRules.JSON_OUT),
                    entry.getKey() + "/" + m + " 绕过了共享纪律块");
                int first = p.indexOf("## OUTPUT RULES (MANDATORY)");
                assertEquals(-1, p.indexOf("## OUTPUT RULES (MANDATORY)", first + 1),
                    entry.getKey() + "/" + m + " 重复了纪律块");
            }
        }
    }

    /** 纪律块只能出现一次 —— 正文里再抄一遍等于又造了一个漂移点。 */
    @Test
    void disciplineAppearsExactlyOnce() {
        for (Market m : Market.values()) {
            for (String p : new String[]{
                    DiagnosisPrompts.plan(m), DiagnosisPrompts.trader(m), DiagnosisPrompts.pm(m)}) {
                int first = p.indexOf("## OUTPUT RULES (MANDATORY)");
                assertTrue(first >= 0);
                assertEquals(-1, p.indexOf("## OUTPUT RULES (MANDATORY)", first + 1),
                    "同一个提示词里纪律块出现了两次");
            }
        }
    }
}
