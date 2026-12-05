package com.jujin.agent.quant.factor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 因子**元数据**基线：每个因子的分类与数据依赖。
 *
 * <p>为什么需要：{@code FactorEngineGoldenTest} 守的是数值，而 {@code dataDeps()}
 * 决定"这个因子需要哪些数据才能算"（预计算据此决定取什么、缺数据时跳过谁）。
 * 元数据错了不会让数值漂移，只会让某些因子在缺数据的环境里被静默跳过 —— 更难发现。
 *
 * <p>这张表是"三处合并成一处"（枚举 + buildDataDeps + buildCategoryMap → 枚举声明）
 * 那次重构的唯一证据：合并前后逐项一致。
 *
 * <p>更新方式（有意改动时）：改 {@code Factor} 的常量声明，并同步这里的期望值。
 */
class FactorMetadataTest {

    private static final String BASELINE = """
        ACCUMULATION|AIGU|[KLINE]
        AIGU_BASE|AIGU|[KLINE]
        AIGU_BEAR|AIGU|[KLINE]
        AIGU_PULLBACK|AIGU|[KLINE]
        AIGU_STRIKE|AIGU|[KLINE]
        ANOMALY|AIGU|[KLINE]
        ASSET_TURNOVER|DEPTH|[FUNDAMENTALS, KLINE]
        BEAR_STRIKE|AIGU|[KLINE]
        BIDIR_DIVERGE|AIGU|[KLINE]
        BOLL_PCT_B|TECHNICAL|[KLINE, TECH_INDICATORS]
        BOLL_WIDTH|TECHNICAL|[KLINE, TECH_INDICATORS]
        CASH_QUALITY|DEPTH|[FUNDAMENTALS, KLINE]
        CONSOL_ZONE|AIGU|[KLINE]
        COUNTER_STRIKE|AIGU|[KLINE]
        CURRENT_RATIO|FINANCIAL|[FUNDAMENTALS, KLINE]
        DEBT|FINANCIAL|[FUNDAMENTALS, KLINE]
        DIVIDEND|VALUATION|[FUNDAMENTALS, KLINE]
        EFFECTIVE_VOLUME|AIGU|[KLINE]
        EPS_GROWTH|GROWTH|[FUNDAMENTALS, KLINE]
        EXPECT_PEG|VALUATION|[CONSENSUS_CACHE, FUNDAMENTALS, KLINE]
        EXPECT_REVISION|GROWTH|[CONSENSUS_CACHE, FUNDAMENTALS, KLINE]
        GROSS_MARGIN|QUALITY|[FUNDAMENTALS, KLINE]
        GROWTH_ACCEL|GROWTH|[FUNDAMENTALS, KLINE]
        HORIZON_DIST|AIGU|[KLINE]
        MACD_DIF|TECHNICAL|[KLINE, TECH_INDICATORS]
        MARGIN_BAL_RATIO|SENTIMENT|[KLINE, MARGIN_CACHE]
        MARGIN_NET_BUY|SENTIMENT|[KLINE, MARGIN_CACHE]
        MOMENTUM_ACCEL|MOMENTUM|[KLINE]
        MOMENTUM_CLIMAX|AIGU|[KLINE]
        MOMENTUM|MOMENTUM|[KLINE]
        NET_MARGIN|QUALITY|[FUNDAMENTALS, KLINE]
        PATTERN_123|AIGU|[KLINE]
        PB|VALUATION|[FUNDAMENTALS, KLINE]
        PEG|VALUATION|[FUNDAMENTALS, KLINE]
        PE_PCTL|VALUATION|[FUNDAMENTALS, KLINE, VALUATION_CACHE]
        PE|VALUATION|[FUNDAMENTALS, KLINE]
        PRICE52W|MOMENTUM|[KLINE]
        PS|VALUATION|[FUNDAMENTALS, KLINE]
        REL_MOMENTUM|MOMENTUM|[KLINE]
        REVENUE_SCALE|SCALE|[FUNDAMENTALS, KLINE]
        REVERSAL|AIGU|[KLINE]
        REV_GROWTH|GROWTH|[FUNDAMENTALS, KLINE]
        ROADMAP|AIGU|[KLINE]
        ROE|QUALITY|[FUNDAMENTALS, KLINE]
        RSI|TECHNICAL|[KLINE, TECH_INDICATORS]
        SELLER_OVERHANG|AIGU|[KLINE]
        STABILITY|QUALITY|[FUNDAMENTALS, KLINE]
        TRUE_PROFIT|DEPTH|[FUNDAMENTALS, KLINE]
        VOLUME_STRUCTURE|AIGU|[KLINE]
        VOLUME|MOMENTUM|[KLINE]
        VOL_PRICE_DIR|AIGU|[KLINE]
        VOL_UNIFORM|AIGU|[KLINE]
        WAVE_POSITION|AIGU|[KLINE]
        """;

    @Test
    void metadataMatchesBaseline() {
        // 与声明顺序无关：只比"每个因子的分类与依赖"，不比枚举排列（排列可变，元数据不该变）
        var actual = new java.util.ArrayList<String>();
        for (var f : Factor.values()) {
            actual.add(f.name() + "|" + f.category() + "|"
                + f.dataDeps().stream().map(Enum::name).sorted().toList());
        }
        actual.sort(null);
        var expected = new java.util.ArrayList<>(BASELINE.lines().toList());
        expected.sort(null);
        assertEquals(expected, actual,
            "因子元数据与基线不一致 —— 若是有意改动，请同步基线并确认预计算依赖仍然正确");
    }

    /** 每个因子都必须声明分类与至少一项数据依赖（构造参数是必填的，这里再兜一层语义）。 */
    @Test
    void everyFactorDeclaresCategoryAndDeps() {
        for (var f : Factor.values()) {
            assertNotNull(f.category(), f.name() + " 缺分类");
            assertFalse(f.dataDeps().isEmpty(), f.name() + " 未声明数据依赖");
        }
    }

    /**
     * 每个因子都必须有计算器 —— "新增因子只改一处"的长期防线。
     *
     * <p>没有这条断言，"新增因子只改枚举声明"很容易退化成"新增因子忘了写公式，
     * 静默不产出"：编译能过、元数据能过，但该因子在任何股票上都缺失。
     *
     * <p>{@link FactorCalc#EXTERNAL} 只允许技术指标使用（它们由
     * {@code TechPrecomputeService} 独立计算），防止普通因子借占位符绕过公式。
     */
    @Test
    void everyFactorHasCalculator() {
        for (var f : Factor.values()) {
            var calc = f.calc();
            assertNotNull(calc, f.name() + " 缺计算器 —— 请在 Factor 常量声明上给出公式");
            if (calc == FactorCalc.EXTERNAL) {
                assertTrue(f.dataDeps().contains(Factor.DataDep.TECH_INDICATORS),
                    f.name() + " 使用了 EXTERNAL 占位计算器，但未声明 TECH_INDICATORS");
            }
        }
    }
}
