package com.jujin.agent.quant;

import com.jujin.agent.quant.strategy.ScoreSlot;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一只股票的完整评分结果。
 *
 * <p>四个维度分 + 三种风格综合分，消费端按需排序。
 */
public record StockScore(
        String code,
        String name,
        String industry,
        double techScore,
        double fundamentalScore,
        double sentimentScore,
        double flowScore,
        double valueScore,
        double momentumScore,
        double garpScore,
        double aiguScore,
        double valuationScore,
        double roadmapStage,  // 路线图阶段 0-80
        double bearStrike,    // 空头逆击强度
        double counterStrike, // 多头逆击强度
        double consolZone,    // 横盘整理强度
        double aiguBase,      // 基座质量（长窄幅整理段）
        double aiguBear,      // 阴出质量（杀跌深度+缩量+衰竭）
        double aiguStrike,    // 阳现质量（有效放量突破+序位正确）
        double aiguPullback   // 缩量回调质量（近20日回调腿：深度+缩量+不破位）
) {
    /**
     * 兼容构造 — 未提供形态三件套时按 0 处理（现行 aigu 门控不读这几个因子，
     * 0 表示"无基座"，对形态还原门控而言即不通过，安全方向）。
     */
    public StockScore(String code, String name, String industry,
                      double techScore, double fundamentalScore, double sentimentScore, double flowScore,
                      double valueScore, double momentumScore, double garpScore, double aiguScore,
                      double valuationScore, double roadmapStage, double bearStrike,
                      double counterStrike, double consolZone) {
        this(code, name, industry, techScore, fundamentalScore, sentimentScore, flowScore,
            valueScore, momentumScore, garpScore, aiguScore, valuationScore, roadmapStage,
            bearStrike, counterStrike, consolZone, 0, 0, 0, 0);
    }

    /** 兼容构造 — 含三件套但无回调腿（旧数据文件）。 */
    public StockScore(String code, String name, String industry,
                      double techScore, double fundamentalScore, double sentimentScore, double flowScore,
                      double valueScore, double momentumScore, double garpScore, double aiguScore,
                      double valuationScore, double roadmapStage, double bearStrike,
                      double counterStrike, double consolZone,
                      double aiguBase, double aiguBear, double aiguStrike) {
        this(code, name, industry, techScore, fundamentalScore, sentimentScore, flowScore,
            valueScore, momentumScore, garpScore, aiguScore, valuationScore, roadmapStage,
            bearStrike, counterStrike, consolZone, aiguBase, aiguBear, aiguStrike, 0);
    }
    /**
     * 按**槽位**取综合分 —— 排序的规范入口。
     *
     * <p>槽位由插件自己声明（{@code StrategyPlugin.slot()}），基座不再按字符串猜。
     */
    public double compositeFor(ScoreSlot slot) {
        if (slot == null) return valueScore;
        return switch (slot) {
            case VALUE    -> valueScore;
            case MOMENTUM -> momentumScore;
            case GARP     -> garpScore;
            case AIGU     -> aiguScore;
        };
    }

    /**
     * 按策略 id 取综合分。
     *
     * <p>历史缺陷：这里只认 {@code momentum/garp/aigu}，{@code pullback}、
     * {@code aigu-base}、{@code aigu-nhb} 落到 default 分支 → **按 valueScore 排序**，
     * 于是 {@code /api/batch/scores?strategy=pullback} 返回的是按价值分排的队列。
     * 现改为经 {@link ScoreSlot#ofId} 解析，未知 id 仍退回 valueScore（保持旧行为）。
     */
    public double compositeFor(String strategy) {
        return compositeFor(ScoreSlot.ofId(strategy).orElse(ScoreSlot.VALUE));
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("name", name);
        m.put("industry", industry);
        m.put("techScore", techScore);
        m.put("fundamentalScore", fundamentalScore);
        m.put("sentimentScore", sentimentScore);
        m.put("flowScore", flowScore);
        m.put("valueScore", valueScore);
        m.put("momentumScore", momentumScore);
        m.put("garpScore", garpScore);
        m.put("aiguScore", aiguScore);
        m.put("valuationScore", valuationScore);
        m.put("roadmapStage", roadmapStage);
        m.put("bearStrike", bearStrike);
        m.put("counterStrike", counterStrike);
        m.put("consolZone", consolZone);
        m.put("aiguBase", aiguBase);
        m.put("aiguBear", aiguBear);
        m.put("aiguStrike", aiguStrike);
        m.put("aiguPullback", aiguPullback);
        return m;
    }
}
