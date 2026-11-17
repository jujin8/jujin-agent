package com.jujin.agent.assess.node;

import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DecisionPlanConsistencyTest {

    private static final String INVALIDATION = """
        [{"kind":"price_below","value":"52.40","window":"30d","why":"支撑失效"},
         {"kind":"price_above","value":"57.00","window":"30d","why":"右侧确认"}]
        """;

    @Test
    void holdZeroRemovesNewEntryActionsAndKeepsTriggers() {
        var plans = DecisionPlanConsistency.settle(
            Decision.HOLD, BigDecimal.ZERO,
            "在54-57分批建仓，首笔买入5%", "盘中回踩买入，分3批建仓",
            INVALIDATION, "跌破48.00离场");

        assertFalse(plans.investmentPlan().contains("分批建仓"), plans.investmentPlan());
        assertFalse(plans.investmentPlan().contains("首笔买入"), plans.investmentPlan());
        assertFalse(plans.tradingPlan().contains("分3批建仓"), plans.tradingPlan());
        assertFalse(plans.tradingPlan().contains("盘中回踩买入"), plans.tradingPlan());
        assertTrue(plans.investmentPlan().contains("52.40"), plans.investmentPlan());
        assertTrue(plans.investmentPlan().contains("57.00"), plans.investmentPlan());
        assertTrue(plans.investmentPlan().contains("48.00"), plans.investmentPlan());
    }

    @Test
    void sellZeroAlsoUsesTriggerOnlyPlan() {
        var plans = DecisionPlanConsistency.settle(
            Decision.SELL, BigDecimal.ZERO,
            "建仓计划", "买入计划", INVALIDATION, "");
        assertFalse(plans.investmentPlan().contains("建仓计划"));
        assertFalse(plans.tradingPlan().contains("买入计划"));
        assertTrue(plans.investmentPlan().contains("SELL"));
    }

    @Test
    void buyWithPositivePositionKeepsTheActionablePlan() {
        var plans = DecisionPlanConsistency.settle(
            Decision.BUY, BigDecimal.valueOf(5),
            "分批建仓计划", "盘中回踩买入", INVALIDATION, "止损48");
        assertTrue(plans.investmentPlan().contains("分批建仓计划"));
        assertTrue(plans.tradingPlan().contains("盘中回踩买入"));
    }

    @Test
    void missingInvalidationStillProducesConditionOnlyText() {
        var plans = DecisionPlanConsistency.settle(
            Decision.HOLD, BigDecimal.ZERO, "分批建仓", "买入", "[]", "");
        assertFalse(plans.investmentPlan().contains("分批建仓"));
        assertTrue(plans.investmentPlan().contains("暂未给出结构化触发条件"));
    }
}
