package com.jujin.agent.assess.assembly;

import com.jujin.agent.assess.core.KEY;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.FlowException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** light 模式跳过 full-only 分支时，flow engine 的 dead end 不能被当成诊断失败。 */
class AnalyseGraphDeadEndTest {

    private static FlowException deadEnd(String node) {
        return new FlowException("Graph 'stock-diagnosis' did not complete: dead end at node '"
            + node + "' in graph 'stock-diagnosis'");
    }

    @Test
    void ignoresFullOnlyJoinAfterLightResultExists() {
        var ctx = FlowContext.of();
        ctx.put(KEY.PM_DECISION, "BUY");
        assertTrue(AnalyseGraph.ignorableLightDeadEnd("light", ctx, deadEnd("post_debate_join")));
        assertTrue(AnalyseGraph.ignorableLightDeadEnd("light", ctx, deadEnd("risk_join_0")));
        assertTrue(AnalyseGraph.ignorableLightDeadEnd("light", ctx, deadEnd("pre_pm_join")));
    }

    @Test
    void doesNotIgnoreRealDeadEndsOrMissingLightResult() {
        var ctx = FlowContext.of();
        ctx.put(KEY.PM_DECISION, "BUY");
        assertFalse(AnalyseGraph.ignorableLightDeadEnd("light", ctx, deadEnd("join")));
        assertFalse(AnalyseGraph.ignorableLightDeadEnd("full", ctx, deadEnd("post_debate_join")));

        var noResult = FlowContext.of();
        assertFalse(AnalyseGraph.ignorableLightDeadEnd("light", noResult,
            deadEnd("post_debate_join")));
    }
}
