package com.jujin.agent.quant;

import com.jujin.agent.quant.def.AiguStrategyDef;
import com.jujin.agent.quant.def.GarpStrategyDef;
import com.jujin.agent.quant.def.MomentumStrategyDef;
import com.jujin.agent.quant.def.ValueStrategyDef;

import java.util.Map;

/**
 * 策略定义枚举 — 三策略递进: 价值(保守)→GARP(平衡)→动量(激进)。
 *
 * <p>每个常量委托给独立的策略定义类({@code quant/def/}),
 * 便于扩展新策略而不修改核心枚举逻辑。
 *
 * <p>新增策略只需:
 * <ol>
 *   <li>新建 XxxStrategyDef.java (因子权重+元数据)
 *   <li>在下面加一个枚举常量
 *   <li>BatchScoreEngine / StrategyBacktestService 自动生效
 * </ol>
 */
public enum StrategyDef {

    /** 价值逆向 — 大市值龙头,稳定分红,低估值,等风来。保守型。 */
    VALUE(ValueStrategyDef.ID, ValueStrategyDef.LABEL, ValueStrategyDef.DESCRIPTION,
        ValueStrategyDef.SUGGESTED_DAYS,
        ValueStrategyDef.BENCHMARK, "价值型: 大市值龙头,盈利稳定,分红可靠",
        ValueStrategyDef.factorWeights()),

    /** 趋势动量 — 强势趋势,热点板块,放量突破。激进型,偏小市值。 */
    MOMENTUM(MomentumStrategyDef.ID, MomentumStrategyDef.LABEL, MomentumStrategyDef.DESCRIPTION,
        MomentumStrategyDef.SUGGESTED_DAYS,
        MomentumStrategyDef.BENCHMARK, "动量型: 强势趋势,热门板块,放量突破",
        MomentumStrategyDef.factorWeights()),

    /** GARP — 以合理价格买成长。平衡型。 */
    GARP(GarpStrategyDef.ID, GarpStrategyDef.LABEL, GarpStrategyDef.DESCRIPTION,
        GarpStrategyDef.SUGGESTED_DAYS,
        GarpStrategyDef.BENCHMARK, "成长型: 高成长+合理估值+行业景气",
        GarpStrategyDef.factorWeights()),

    /** aigu — 强势股回调续涨（借用艾古词汇）：量价形态+路线图+逆击。中高风险。 */
    AIGU(AiguStrategyDef.ID, AiguStrategyDef.LABEL, AiguStrategyDef.DESCRIPTION,
        AiguStrategyDef.SUGGESTED_DAYS,
        AiguStrategyDef.BENCHMARK, "艾古型(续涨): 强势股回调后放量突破续涨（浪位+路线图+逆击门控）",
        AiguStrategyDef.factorWeights());

    private final String id;
    private final String label;
    private final String description;
    private final int suggestedDays;
    private final String benchmarkCode;
    private final String reasonTemplate;
    private final Map<Factor, Double> factorWeights;

    StrategyDef(String id, String label, String description,
                int suggestedDays, String benchmarkCode,
                String reasonTemplate, Map<Factor, Double> factorWeights) {
        this.id = id;
        this.label = label;
        this.description = description;
        this.suggestedDays = suggestedDays;
        this.benchmarkCode = benchmarkCode;
        this.reasonTemplate = reasonTemplate;
        this.factorWeights = factorWeights;
    }

    public String id() { return id; }
    public String label() { return label; }
    public String description() { return description; }
    public int suggestedDays() { return suggestedDays; }
    public String benchmarkCode() { return benchmarkCode; }
    public String reasonTemplate() { return reasonTemplate; }
    public Map<Factor, Double> factorWeights() { return factorWeights; }

    /** 多因子引擎综合分。 */
    public double score(StockFactors factors) {
        return factors.score(factorWeights);
    }

}
