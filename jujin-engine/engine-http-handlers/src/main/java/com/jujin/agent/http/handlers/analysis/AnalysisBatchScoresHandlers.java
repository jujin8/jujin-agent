package com.jujin.agent.http.handlers.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.quant.strategy.AiguPattern;
import com.jujin.agent.quant.strategy.AiguSelectionService;
import com.jujin.agent.quant.score.BatchScoreEngine;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.score.RecommendationService;
import com.jujin.agent.quant.factor.StockFactors;
import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.http.support.ApiException;
import com.jujin.agent.http.support.StrategyLookup;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.http.support.ApiSupport.dateParam;
import static com.jujin.agent.http.support.ApiSupport.intParam;
import static com.jujin.agent.http.support.ApiSupport.pathVar;
import static com.jujin.agent.http.support.ApiSupport.queryParam;

/**
 * Batch 评分查询 HTTP handlers — 评分明细 / 艾古实际可买清单 / 荐股输出
 * （原 AnalysisBatchHandlers 评分查询段）。
 */
public final class AnalysisBatchScoresHandlers {

    private AnalysisBatchScoresHandlers() {}

    /**
     * GET /api/batch/scores — 查询评分结果。
     *
     * <p>每条评分附 {@code aiguPattern}/{@code aiguFail}：艾古买入条件（五条件合取，
     * 见 {@link AiguPattern}）的判定与未满足条件名——<b>分数排名 ≠ 实际可买</b>，
     * 少了这层信息名单不可行动。响应头带 {@code aiguGate}/{@code aiguWeakZone}。
     */
    public static final class BatchScores implements RouteHandler {
        private final BatchScoringService service;
        private final AiguSelectionService selection;
        public BatchScores(@Inject BatchScoringService service,
                           @Inject AiguSelectionService selection) {
            this.service = service;
            this.selection = selection;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String dateStr = queryParam(ctx, "date", MarketTime.today().toString());
            int topN = intParam(ctx, "topN", 50);
            String rawStrategy = queryParam(ctx, "strategy");
            String strategy = rawStrategy == null || rawStrategy.isBlank()
                ? null : StrategyPlugin.canonicalId(rawStrategy);
            if (!service.knowsStrategy(strategy)) {
                throw new ApiException(400, "未知策略: " + rawStrategy + "（可选: "
                    + String.join(", ", service.strategyIds()) + "）");
            }
            var date = dateParam(dateStr, MarketTime.today(), "date");
            var scores = service.queryScores(date, topN, strategy);
            var gate = selection.gateFor(date);
            var rows = scores.stream()
                .map(s -> scoreView(s, AiguPattern.failures(s, gate.gate())))
                .toList();
            ctx.sendJson(200, new com.jujin.agent.http.dto.QuantViews.BatchScores(
                dateStr, rows.size(), strategy != null ? strategy : "all",
                gate.gate(), gate.weakZone(), rows));
        }
    }

    /**
     * GET /api/selection/aigu — 艾古规则优先选股。
     *
     * <p>先扫全市场跑 R1–R8，再排序；{@code selected} = BUY，
     * {@code rejected} = AVOID/WATCH（附原因）。旧的 {@code gate}/{@code weakZone}
     * 仅作兼容展示，{@code gateApplied=false} 表示不再用 aiguScore≥50 过滤。
     */
    public static final class AiguSelection implements RouteHandler {
        private final AiguSelectionService selection;
        public AiguSelection(@Inject AiguSelectionService selection) { this.selection = selection; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String dateStr = queryParam(ctx, "date", MarketTime.today().toString());
            int limit = intParam(ctx, "limit", 10);
            String mode = queryParam(ctx, "mode");
            if (mode != null && !mode.isBlank() && !"current".equalsIgnoreCase(mode.strip())) {
                throw new ApiException(400, "门控模式已移除: " + mode + "（只保留现行门控）");
            }
            var date = dateParam(dateStr, MarketTime.today(), "date");
            var sel = selection.select(date, limit);
            var gate = sel.gate();
            ctx.sendJson(200, new com.jujin.agent.http.dto.QuantViews.AiguSelection(
                sel.date().toString(), gate.gate(), gate.weakZone(),
                gate.contextDate() == null ? null : gate.contextDate().toString(),
                gate.timingScore(), gate.drawdown60d(),
                "aigu-r1-r8-v1", false,
                sel.considered(), sel.passed(), sel.avoided(), sel.watching(),
                sel.dataSkipped(),
                sel.selected().stream().map(AnalysisBatchScoresHandlers::selectionView).toList(),
                sel.rejected().stream().map(AnalysisBatchScoresHandlers::selectionView).toList()));
        }
    }

    /** GET /api/batch/recommendations — 查看荐股。 */
    public static final class BatchRecommendations implements RouteHandler {
        private final RecommendationService service;
        public BatchRecommendations(@Inject RecommendationService service) { this.service = service; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var rec = service.getLatest();
            if (rec == null) {
                throw new ApiException(404,
                    "暂无荐股结果 — 请先运行 POST /api/batch/run");
            }
            ctx.sendJson(200, rec.toJson());
        }
    }

    /** GET /api/strategy/score/{code} — 单只股票多策略评分 + 因子明细。 */
    public static final class StrategyScore implements RouteHandler {
        private final BatchScoreEngine scoreEngine;
        private final StockCatalogPort stockInfoIndex;
        private final FactorEngine factorEngine;
        private final List<StrategyPlugin> strategyPlugins;

        @Inject
        public StrategyScore(BatchScoreEngine scoreEngine, StockCatalogPort stockInfoIndex,
                              FactorEngine factorEngine, List<StrategyPlugin> strategyPlugins) {
            this.scoreEngine = scoreEngine;
            this.stockInfoIndex = stockInfoIndex;
            this.factorEngine = factorEngine;
            this.strategyPlugins = strategyPlugins;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            String strategy = queryParam(ctx, "strategy", "");
            var identity = stockInfoIndex.getIdentity(code);
            if (identity == null) {
                throw new ApiException(404, "未知股票: " + code);
            }

            var score = scoreEngine.scoreStock(identity);
            if (score == null) {
                throw new ApiException(404, "数据不足，无法评分: " + code);
            }

            // 获取因子明细
            var factors = factorEngine.compute(identity, MarketTime.today());

            // 四策略综合分
            var scores = new com.jujin.agent.http.dto.QuantViews.StrategyScores(
                Math.round(score.aiguScore() * 10) / 10.0,
                Math.round(score.valueScore() * 10) / 10.0,
                Math.round(score.momentumScore() * 10) / 10.0,
                Math.round(score.garpScore() * 10) / 10.0);

            // 因子明细 — 按 canonical strategy 过滤或全量；未知 id 直接 400，不静默换策略。
            String strategyId = null;
            String strategyLabel = null;
            com.jujin.agent.http.dto.QuantViews.FactorList factorList = null;
            Map<String, List<Double>> factorGroups = null;
            if (!strategy.isBlank()) {
                var plugin = StrategyLookup.resolve(strategyPlugins, strategy);
                if (plugin == null) {
                    throw new ApiException(400, "未知策略: " + strategy + "（可选: "
                        + StrategyLookup.ids(strategyPlugins) + "）");
                }
                strategyId = plugin.id();
                strategyLabel = plugin.label();
                factorList = factorsForStrategy(factors, plugin);
            } else {
                // 默认：返回所有 AIGU + 技术 + 动量核心因子
                factorGroups = factorsSummary(factors);
            }

            ctx.sendJson(200, new com.jujin.agent.http.dto.QuantViews.StrategyScore(
                score.code(), score.name(), score.industry(), scores,
                strategyId, strategyLabel, factorList, factorGroups,
                Math.round(score.roadmapStage())));
        }

        /** 返回指定策略有权重的全部因子（包含权重和强度）。 */
        private static com.jujin.agent.http.dto.QuantViews.FactorList factorsForStrategy(
                StockFactors factors, StrategyPlugin plugin) {
            var list = new java.util.ArrayList<com.jujin.agent.http.dto.QuantViews.FactorItem>();
            // 按权重绝对值降序排列
            plugin.factorWeights().entrySet().stream()
                .filter(e -> e.getValue() != 0)
                .sorted((a, b) -> Double.compare(Math.abs(b.getValue()), Math.abs(a.getValue())))
                .forEach(e -> {
                    Factor f = e.getKey();
                    double w = Math.round(e.getValue() * 1000) / 1000.0;
                    list.add(new com.jujin.agent.http.dto.QuantViews.FactorItem(
                        f.name(), f.category().name(), w,
                        factors.has(f) ? Math.round(factors.get(f) * 10) / 10.0 : null,
                        w > 0 ? "正向" : w < 0 ? "负向" : "中性"));
                });
            return new com.jujin.agent.http.dto.QuantViews.FactorList(list.size(), list);
        }

        /** 返回核心里程碑因子摘要（AIGU + 技术 + 动量 + 质量底线）。 */
        private static Map<String, List<Double>> factorsSummary(StockFactors factors) {
            var groups = new LinkedHashMap<String, List<Double>>();
            for (var g : List.of(
                Map.entry("AIGU", List.of(Factor.ROADMAP, Factor.ACCUMULATION, Factor.REVERSAL,
                    Factor.PATTERN_123, Factor.COUNTER_STRIKE, Factor.VOL_PRICE_DIR)),
                Map.entry("技术", List.of(Factor.MACD_DIF, Factor.RSI, Factor.BOLL_PCT_B)),
                Map.entry("动量", List.of(Factor.MOMENTUM, Factor.PRICE52W, Factor.VOLUME)),
                Map.entry("质量底线", List.of(Factor.TRUE_PROFIT, Factor.STABILITY, Factor.DEBT))
            )) {
                var items = new java.util.ArrayList<Double>();
                g.getValue().forEach(f -> {
                    if (factors.has(f)) items.add(Math.round(factors.get(f) * 10) / 10.0);
                });
                if (!items.isEmpty()) groups.put(g.getKey(), items);
            }
            return groups;
        }
    }

    /** 评分 + 艾古形态判定 → DTO（批量评分与艾古选股共用）。 */
    public static com.jujin.agent.http.dto.QuantViews.ScoredStock scoreView(
            com.jujin.agent.quant.contract.StockScore s, List<String> failed) {
        return new com.jujin.agent.http.dto.QuantViews.ScoredStock(
            s.code(), s.name(), s.industry(),
            s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore(),
            s.valueScore(), s.momentumScore(), s.garpScore(), s.aiguScore(),
            s.valuationScore(), s.roadmapStage(),
            s.bearStrike(), s.counterStrike(), s.consolZone(),
            s.aiguBase(), s.aiguBear(), s.aiguStrike(), s.aiguPullback(),
            failed.isEmpty(), failed, null);
    }

    static com.jujin.agent.http.dto.QuantViews.ScoredStock selectionView(
            AiguSelectionService.Entry e) {
        var d = e.decision();
        var s = e.score();
        return new com.jujin.agent.http.dto.QuantViews.ScoredStock(
            e.code(), e.name(), s.industry(),
            s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore(),
            s.valueScore(), s.momentumScore(), s.garpScore(), s.aiguScore(),
            s.valuationScore(), s.roadmapStage(),
            s.bearStrike(), s.counterStrike(), s.consolZone(),
            s.aiguBase(), s.aiguBear(), s.aiguStrike(), s.aiguPullback(),
            d.action() == com.jujin.agent.quant.factor.AiguAction.BUY, e.failed(),
            new com.jujin.agent.http.dto.QuantViews.AiguRuleView(
                d.action().name(), d.channel().name(), d.strength(),
                d.hasStopLoss() ? d.stopLoss() : null,
                d.exitExisting(), d.reason(), d.invalidation()));
    }
}
