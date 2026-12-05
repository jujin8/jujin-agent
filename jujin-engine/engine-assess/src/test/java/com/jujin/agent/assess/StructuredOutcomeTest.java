package com.jujin.agent.assess;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.contract.PmOutput;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **结论的结构化落地** —— 失效条件 + 降级标记必须进 `DiagnosisResult`。
 *
 * <p>为什么这两样重要到要单独测：
 * <ul>
 *   <li><b>失效条件</b>：`exit_plan`/`risk` 是给人读的文本，机器用它做不了事。
 *       只有结构化的 {@code {kind,value,window,why}} 才能自动建预警、跑对照回测、
 *       写进账本记下"当时说什么条件下我会认错"</li>
 *   <li><b>降级标记</b>：HOLD 是"看过之后判断持有"，degraded 是"**没资格判断**"。
 *       混为一个是账本污染源 —— 会把"没结论"记成"看空但没跌"</li>
 * </ul>
 */
class StructuredOutcomeTest {

    private static FlowContext ctx() {
        return FlowContext.of();
    }

    /** PM 正常路径：结构化失效条件必须原样落进 ctx。 */
    @Test
    void normalPathCarriesInvalidation() {
        var ctx = ctx();
        String invalidation = "[{\"kind\":\"price_below\",\"value\":\"21.0\","
            + "\"window\":\"30d\",\"why\":\"跌破止损位说明逻辑失效\"}]";
        PmOutput.commit(ctx, "BUY", "80", "理由", 30, 50, "风险", "退出", "建仓", invalidation);

        assertEquals(invalidation, ctx.getAs(KEY.PM_INVALIDATION),
            "失效条件不得被改写 —— 消费方要的是模型给的原样条件");
        assertFalse("[]".equals(ctx.getAs(KEY.PM_INVALIDATION)));
    }

    /** position 只表示新仓目标：非看多决策必须归零，不能把现有持仓写进该字段。 */
    @Test
    void nonBullishDecisionsForceNewPositionToZero() {
        var hold = ctx();
        PmOutput.commit(hold, "HOLD", "60", "持有", 40, 15, "风险", "退出", "现有持仓可持有", "[]");
        assertEquals("HOLD", hold.getAs(KEY.PM_DECISION));
        assertEquals("0", hold.getAs(KEY.PM_POSITION));

        var underweight = ctx();
        PmOutput.commit(underweight, "UNDERWEIGHT", "60", "减仓", 20, 15,
            "风险", "退出", "现有持仓减仓", "[]");
        assertEquals("0", underweight.getAs(KEY.PM_POSITION));
    }

    /** 看多却没有新仓目标：降级成 HOLD，避免 BUY 0% 的自相矛盾。 */
    @Test
    void bullishDecisionWithZeroPositionDowngradesToHold() {
        var ctx = ctx();
        PmOutput.commit(ctx, "BUY", "70", "看多", 0, 15, "风险", "退出", "", "[]");
        assertEquals("HOLD", ctx.getAs(KEY.PM_DECISION));
        assertEquals("0", ctx.getAs(KEY.PM_POSITION));
    }

    /** 模型没给/给空 → 写 `[]` 而不是 null：下游要能区分"给了空的"与"这版没字段"。 */
    @Test
    void missingInvalidationBecomesEmptyArray() {
        var ctx = ctx();
        PmOutput.commit(ctx, "HOLD", "50", "理由", 0, 50, "风险", "退出", "建仓", null);
        assertEquals("[]", ctx.getAs(KEY.PM_INVALIDATION));

        var ctx2 = ctx();
        PmOutput.commit(ctx2, "HOLD", "50", "理由", 0, 50, "风险", "退出", "建仓", "  ");
        assertEquals("[]", ctx2.getAs(KEY.PM_INVALIDATION));
    }

    /** **降级路径**：带 DEGRADED 标记 + 空失效条件 + 置信度 0。 */
    @Test
    void degradedPathIsMarkedAndHasNoInvalidation() {
        var ctx = ctx();
        PmOutput.commitDegraded(ctx, "6/7 分析师失败");

        assertEquals("true", String.valueOf((Object) ctx.getAs(KEY.DEGRADED)));
        assertEquals("[]", ctx.getAs(KEY.PM_INVALIDATION), "没有判断就没有失效条件");
        assertEquals("0", ctx.getAs(KEY.PM_CONFIDENCE));
        assertTrue(String.valueOf((Object) ctx.getAs(KEY.PM_REASONING)).contains("不构成决策建议"));
    }

    /** 异常 / null 路径同样写 `[]` —— 三条失败路径不能有一条漏。 */
    @Test
    void errorAndNullPathsAlsoWriteEmptyArray() {
        var e = ctx();
        PmOutput.commitError(e, "LLM 超时");
        assertEquals("[]", e.getAs(KEY.PM_INVALIDATION));

        var n = ctx();
        PmOutput.commitNull(n);
        assertEquals("[]", n.getAs(KEY.PM_INVALIDATION));
    }

    /** `hasInvalidation()` 的判据：`[]` / 空白 视为没给。 */
    @Test
    void hasInvalidationDistinguishesEmptyFromPresent() {
        var none = result("[]", false);
        assertFalse(none.hasInvalidation());

        var blank = result("", false);
        assertFalse(blank.hasInvalidation());

        var given = result("[{\"kind\":\"event\"}]", false);
        assertTrue(given.hasInvalidation());
    }

    /** 降级与 HOLD 必须是两件事：decision 都是 HOLD，但 degraded 区分它们。 */
    @Test
    void degradedIsDistinctFromPlainHold() {
        var plain = result("[]", false);
        var degraded = result("[]", true);

        assertEquals(plain.decision(), degraded.decision(), "决策值相同（都是 HOLD）");
        assertNotEquals(plain.degraded(), degraded.degraded(), "但降级标记必须不同");
        assertTrue(degraded.degraded(), "否则账本会把「没结论」记成「看空但没跌」");
    }

    /** 空 invalidation 构造时归一成 `[]`，全链路只有一个空值表示。 */
    @Test
    void nullInvalidationNormalisesToEmptyArray() {
        assertEquals("[]", result(null, false).invalidation());
    }

    private static DiagnosisResult result(String invalidation, boolean degraded) {
        return new DiagnosisResult("600519", "贵州茅台", "2026-11-06",
            DiagnosisResult.Decision.HOLD, java.math.BigDecimal.valueOf(0.7),
            "理由", java.util.List.of(), "", "", "", "",
            java.math.BigDecimal.ZERO, "", "", "", null,
            invalidation, degraded, degraded ? "6/7 失败" : "");
    }
}
