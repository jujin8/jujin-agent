package com.jujin.agent.assess.render;

import com.jujin.agent.assess.core.AnalystRole;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.PromptRules;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** P1-1：共享提示词只能有一份，合并后各市场/立场仍保留差异。 */
class PromptDedupTest {

    private static int count(String text, String needle) {
        int n = 0, from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            n++;
            from += needle.length();
        }
        return n;
    }

    @Test
    void pmDecisionCoreIsSharedByDagAndAgentPm() {
        String core = PromptRules.PM_DECISION_CORE;
        assertTrue(core.contains("DECISION DISCIPLINE"), core);
        for (String prompt : new String[]{
                DiagnosisPrompts.pm(Market.CN), AgentPrompts.pmAgentSystem(Market.CN)}) {
            assertEquals(1, count(prompt, core), "PM 决策纪律必须只出现一次");
            assertTrue(prompt.contains("position is the target for a NEW position"), prompt);
        }
    }

    @Test
    void bothPmModesDeclareTheFullDecisionContractOnce() {
        String decisions = Arrays.stream(DiagnosisResult.Decision.values())
            .map(Enum::name).collect(Collectors.joining("|"));
        var keys = List.of(KEY.LLM_PM_DECISION, KEY.LLM_PM_CONFIDENCE, KEY.LLM_PM_REASONING,
            KEY.LLM_PM_POSITION, KEY.LLM_PM_RISK, KEY.LLM_PM_EXIT_PLAN,
            KEY.LLM_PM_STOCKHOLDERS_PLAN, KEY.LLM_PM_INVALIDATION);
        for (Market market : Market.values()) {
            for (String prompt : List.of(DiagnosisPrompts.pm(market), AgentPrompts.pmAgentSystem(market))) {
                assertEquals(1, count(prompt, decisions), market + " 决策档位与 DiagnosisResult 不一致");
                for (String key : keys) {
                    assertEquals(1, count(prompt, "\"" + key + "\""), market + " 缺少或重复字段 " + key);
                }
            }
        }
    }

    @Test
    void commonAnalystJsonIsShared() {
        for (String role : new String[]{
                AnalystRole.TECHNICAL, AnalystRole.SENTIMENT, AnalystRole.NEWS,
                AnalystRole.POLICY, AnalystRole.LOCKUP, AnalystRole.HOT_MONEY}) {
            String p = AnalystPrompts.systemFor(role, Market.CN, "value");
            assertEquals(1, count(p, PromptRules.ANALYST_JSON), role + " 重复输出块");
        }
        // FUNDAMENTALS 按风格保留 summaryRule 差异，但 JSON 骨架必须仍是一处。
        for (String style : new String[]{"momentum", "value", "garp"}) {
            String p = AnalystPrompts.systemFor(AnalystRole.FUNDAMENTALS, Market.CN, style);
            assertEquals(1, count(p, "Output as JSON:"), style + " 重复输出块");
            assertTrue(p.contains("\"llm_sentiment\""), p);
            assertTrue(p.contains("\"llm_confidence\""), p);
            assertTrue(p.contains("\"llm_summary\""), p);
        }
    }

    @Test
    void mergedRiskPromptKeepsStanceDifferences() {
        for (String stance : new String[]{"aggressive", "conservative", "neutral"}) {
            String p = DebatePrompts.risk(stance, Market.CN);
            assertTrue(p.contains("Judge risk THROUGH the philosophy"), p);
        }
        assertTrue(DebatePrompts.risk("aggressive", Market.CN).contains("MORE AGGRESSIVE"));
        assertTrue(DebatePrompts.risk("conservative", Market.CN).contains("MORE CAUTIOUS"));
        assertTrue(DebatePrompts.risk("neutral", Market.CN).contains("NEUTRAL"));
    }

    @Test
    void mergedTraderPromptKeepsMarketDifferences() {
        String cn = DiagnosisPrompts.trader(Market.CN);
        String us = DiagnosisPrompts.trader(Market.US);
        String hk = DiagnosisPrompts.trader(Market.HK);
        assertTrue(cn.contains("T+1"), cn);
        assertTrue(us.contains("T+0"), us);
        assertTrue(cn.contains("A-share execution variant"), cn);
        assertTrue(us.contains("executing for a US"), us);
        assertTrue(us.contains("盘前/盘后"), us);
        assertTrue(hk.contains("HK stock"), hk);
        assertFalse(hk.contains("盘前/盘后"), hk);
        assertFalse(cn.contains("10%涨跌停"), cn);
        assertEquals(1, count(cn, "Do not repeat the thesis."), cn);
    }
}
