package com.jujin.agent.http.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 量化筛选端点的响应 DTO —— 批量评分、艾古选股、单票策略分、选股器信号、板块热度。
 *
 * <p>这一组的关键语义是**分数排名 ≠ 实际可买**：`ScoredStock` 同时带综合分与
 * `aiguPattern`/`aiguFail`（五条件合取的判定与未满足项）。少这层信息，名单不可行动。
 *
 * <p>空值口径：`timingScore`/`drawdown60d` 为 null 表示当日没有市场上下文；
 * `staleDays` 为 null 表示从未采集（不是"0 天"）。
 */
public final class QuantViews {

    private QuantViews() {}

    // ── 评分 ────────────────────────────────────────────────

    /** 一条评分 + 艾古形态判定（`aiguFail` 为空 = 形态通过）。 */
    public record ScoredStock(String code, String name, String industry,
                              double techScore, double fundamentalScore,
                              double sentimentScore, double flowScore,
                              double valueScore, double momentumScore, double garpScore,
                              double aiguScore, double valuationScore, double roadmapStage,
                              double bearStrike, double counterStrike, double consolZone,
                              double aiguBase, double aiguBear, double aiguStrike,
                              double aiguPullback,
                              boolean aiguPattern, List<String> aiguFail,
                              AiguRuleView aiguRule) {}

    /** 规则引擎决策视图；批量评分接口为 null。 */
    public record AiguRuleView(String action, String channel, double strength,
                               Double stopLoss, boolean exitExisting,
                               String reason, List<String> invalidation) {}

    /** `GET /api/batch/scores`：某日评分明细 + 当日门槛。 */
    public record BatchScores(String date, int count, String strategy,
                              double aiguGate, boolean aiguWeakZone,
                              List<ScoredStock> scores) {}

    /** `GET /api/selection/aigu`：规则优先的可买清单 + 风险/观察清单。 */
    public record AiguSelection(String date, double gate, boolean weakZone,
                                String contextDate, Double timingScore, Double drawdown60d,
                                String ruleEngine, boolean gateApplied,
                                int considered, int passed, int avoided, int watching,
                                int dataSkipped,
                                List<ScoredStock> selected, List<ScoredStock> rejected) {}

    /** 四策略综合分（保留 1 位小数）。 */
    public record StrategyScores(double aigu, double value, double momentum, double garp) {}

    /**
     * `GET /api/strategy/score/{code}`：单票多策略评分 + 因子明细。
     *
     * <p>因子有两种视角：带 `strategy` 时给该策略**有权重**的因子（`factors`）；
     * 不带时给核心因子的分组摘要（`factorGroups`）。两者互斥，另一个为 null。
     */
    public record StrategyScore(String code, String name, String industry,
                                StrategyScores scores,
                                String strategy, String strategyLabel,
                                FactorList factors, Map<String, List<Double>> factorGroups,
                                double roadmapStage) {}

    /** 因子明细：按权重绝对值降序。 */
    public record FactorList(int count, List<FactorItem> items) {}

    /** 一条因子：权重、强度（null = 该因子无值）、方向。 */
    public record FactorItem(String factor, String category, double weight,
                             Double intensity, String direction) {}

    // ── 筛选器 ──────────────────────────────────────────────

    /** `GET /api/screen`：选股器命中的信号。 */
    public record ScreenSignal(String code, String screenerName, BigDecimal score,
                               String reason, String signalDate) {}

    // ── 板块 ────────────────────────────────────────────────

    /** 一个板块条目。 */
    public record SectorEntry(String name, double changePct, int stockCount, String leader) {}

    /** 一天的板块快照。 */
    public record SectorDay(String date, List<SectorEntry> sectors) {}

    /** 窗口内热度最高的板块。 */
    public record HottestSector(String name, int heat, int appearanceDays, double avgChangePct) {}

    /** `GET /api/sectors/trend`：板块走势 + 热度榜。 */
    public record SectorTrend(String source, String requestedSource, String type, String asOf,
                              boolean stale, Long staleDays, List<SectorDay> days,
                              List<HottestSector> hottest) {}

    /** 板块加速度条目。 */
    public record AccelEntry(String name, int heat, int delta, String trend,
                             double avgChange, int consecutiveDays) {}

    /** `GET /api/sectors/acceleration`：板块加速/退潮榜。 */
    public record SectorAcceleration(String source, String requestedSource, String type, int days,
                                     String asOf, boolean stale, Long staleDays,
                                     List<AccelEntry> entries) {}
}
