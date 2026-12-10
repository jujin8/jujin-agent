package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **分析师降级必须进完整性摘要** —— 一次实跑发现的漏报。
 *
 * <p>2026-11-11 用拒答桩跑通"模型拒答"路径时看到：质量门如实算 6/7，
 * 而 `CompletenessGate` 的"降级节点"是空的 —— 因为它的 {@code ERROR_MARKERS}
 * 只列了推理类节点，没有七位分析师。于是"政策这一维因拒答缺失"这件事，
 * **PM 的上下文里完全看不到**。
 */
class CompletenessGateDegradedTest {

    @Test
    void analystFailureShowsUpInTheDegradedList() {
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.MODE, "light");
        // 政策分析师被拒答：当前分析师运行时（AnalystSupport）会写这个锚点
        ctx.put(KEY.error(com.jujin.agent.assess.core.AnalystRole.POLICY),
            "模型拒答（供应商内容策略）：The request was rejected because it was considered high risk");

        new CompletenessGate().check(ctx);

        String summary = NodeOutput.output(ctx, "completeness");
        assertNotNull(summary);
        assertTrue(summary.contains("降级"), "摘要里必须有降级段：" + summary);
        assertTrue(summary.contains("policy"), "降级名单里必须点名政策维度：" + summary);
        assertFalse(summary.contains("analyst_policy"), "对 PM 说话的原文里不该出现内部前缀：" + summary);
    }

    /** 七位分析师都要被覆盖 —— 漏一个就等于那个维度的失败永远看不见。 */
    @Test
    void everyAnalystRoleIsWatched() {
        for (var entry : RoleCatalog.STANDARD.analysts()) {
            var ctx = FlowContext.of();
            ctx.put(KEY.CODE, "600519");
            ctx.put(KEY.MODE, "light");
            ctx.put(KEY.error(entry.id()), "boom");

            new CompletenessGate().check(ctx);

            String summary = NodeOutput.output(ctx, "completeness");
            String shortName = com.jujin.agent.assess.core.AnalystRole.shortName(entry.id());
            assertTrue(summary.contains(shortName),
                entry.id() + " 的失败没进降级名单：" + summary);
        }
    }
}
