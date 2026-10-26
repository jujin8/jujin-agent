package com.jujin.agent.web.handler;

import com.jujin.agent.quant.AiguPattern;
import com.jujin.agent.quant.AiguSelectionService;
import com.jujin.agent.quant.BatchScoreEngine;
import com.jujin.agent.quant.BatchScoringService;
import com.jujin.agent.quant.Factor;
import com.jujin.agent.quant.FactorEngine;
import com.jujin.agent.quant.RecommendationService;
import com.jujin.agent.quant.StockFactors;
import com.jujin.agent.quant.strategy.StrategyPlugin;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.web.ApiException;
import com.jujin.agent.web.ApiSupport;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.web.ApiSupport.dateParam;
import static com.jujin.agent.web.ApiSupport.intParam;
import static com.jujin.agent.web.ApiSupport.pathVar;
import static com.jujin.agent.web.ApiSupport.queryParam;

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
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String dateStr = queryParam(ctx, "date", LocalDate.now().toString());
                int topN = intParam(ctx, "topN", 50);
                String strategy = queryParam(ctx, "strategy");
                var date = dateParam(dateStr, LocalDate.now(), "date");
                var scores = service.queryScores(date, topN, strategy);
                var gate = selection.gateFor(date);
                var result = new LinkedHashMap<String, Object>();
                result.put("date", dateStr);
                result.put("count", scores.size());
                result.put("strategy", strategy != null ? strategy : "all");
                result.put("aiguGate", gate.gate());
                result.put("aiguWeakZone", gate.weakZone());
                result.put("scores", scores.stream().map(s -> {
                    var m = (Map<String, Object>) s.toJson();
                    var failed = AiguPattern.failures(s, gate.gate());
                    m.put("aiguPattern", failed.isEmpty());
                    m.put("aiguFail", failed);
                    return m;
                }).toList());
                ctx.sendJson(200, result);
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /**
     * GET /api/selection/aigu — 艾古实际可买清单。
     *
     * <p>把策略的<b>实际买入条件</b>并入选股：
     * {@code selected} = 形态全过的候选（策略真会买的），
     * {@code rejected} = 分数最高但被闸门拦下的（附未满足条件名）。
     *
     * @param mode 门控模式：current（现行）/ base（基座反转·实验）/ nhb（新高+横盘·实验）
     */
    public static final class AiguSelection implements RouteHandler {
        private final AiguSelectionService selection;
        public AiguSelection(@Inject AiguSelectionService selection) { this.selection = selection; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                String dateStr = queryParam(ctx, "date", LocalDate.now().toString());
                int limit = intParam(ctx, "limit", 10);
                String modeStr = queryParam(ctx, "mode", "current");
                var date = dateParam(dateStr, LocalDate.now(), "date");
                var mode = switch (modeStr == null ? "" : modeStr.toLowerCase().strip()) {
                    case "base" -> com.jujin.agent.quant.AiguPattern.Mode.BASE_REVERSAL;
                    case "nhb" -> com.jujin.agent.quant.AiguPattern.Mode.NEW_HIGH_BASE;
                    default -> com.jujin.agent.quant.AiguPattern.Mode.CURRENT;
                };
                ctx.sendJson(200, selection.select(date, limit, mode).toJson());
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** GET /api/batch/recommendations — 查看荐股。 */
    public static final class BatchRecommendations implements RouteHandler {
        private final RecommendationService service;
        public BatchRecommendations(@Inject RecommendationService service) { this.service = service; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var rec = service.getLatest();
                if (rec == null) {
                    throw new ApiException(404,
                        "暂无荐股结果 — 请先运行 POST /api/batch/run");
                }
                ctx.sendJson(200, rec.toJson());
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }
    }

    /** GET /api/strategy/score/{code} — 单只股票多策略评分 + 因子明细。 */
    public static final class StrategyScore implements RouteHandler {
        private final BatchScoreEngine scoreEngine;
        private final StockInfoIndex stockInfoIndex;
        private final FactorEngine factorEngine;
        private final List<StrategyPlugin> strategyPlugins;

        @Inject
        public StrategyScore(BatchScoreEngine scoreEngine, StockInfoIndex stockInfoIndex,
                              FactorEngine factorEngine, List<StrategyPlugin> strategyPlugins) {
            this.scoreEngine = scoreEngine;
            this.stockInfoIndex = stockInfoIndex;
            this.factorEngine = factorEngine;
            this.strategyPlugins = strategyPlugins;
        }

        @Override public void handle(HttpContext ctx) throws Exception {
            try {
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
                var factors = factorEngine.compute(identity, java.time.LocalDate.now());
                var result = new LinkedHashMap<String, Object>();
                result.put("code", score.code());
                result.put("name", score.name());
                result.put("industry", score.industry());

                // 四策略综合分
                var scores = new LinkedHashMap<String, Object>();
                scores.put("aigu", Math.round(score.aiguScore() * 10) / 10.0);
                scores.put("value", Math.round(score.valueScore() * 10) / 10.0);
                scores.put("momentum", Math.round(score.momentumScore() * 10) / 10.0);
                scores.put("garp", Math.round(score.garpScore() * 10) / 10.0);
                result.put("scores", scores);

                // 因子明细 — 按 strategy 过滤或全量；未知策略回退 value（与旧 StrategyDef.fromId 兜底一致）
                if (!strategy.isBlank()) {
                    var plugin = resolvePlugin(strategy);
                    if (plugin == null) plugin = resolvePlugin("value");
                    if (plugin != null) {
                        result.put("strategy", plugin.id());
                        result.put("strategyLabel", plugin.label());
                        result.put("factors", factorsForStrategy(factors, plugin));
                    } else {
                        result.put("strategy", StrategyPlugin.canonicalId(strategy));
                        result.put("factors", factorsSummary(factors));
                    }
                } else {
                    // 默认：返回所有 AIGU + 技术 + 动量核心因子
                    result.put("factors", factorsSummary(factors));
                }
                result.put("roadmapStage", Math.round(score.roadmapStage()));

                ctx.sendJson(200, result);
            } catch (Exception e) { ApiSupport.fail(ctx, e); }
        }

        /** 按业务 id 解析策略插件（含 CLI/API 兼容别名）。null 表示未知策略。 */
        private StrategyPlugin resolvePlugin(String strategyId) {
            String canonical = StrategyPlugin.canonicalId(strategyId);
            return strategyPlugins.stream()
                .filter(p -> p.id().equals(canonical))
                .findFirst().orElse(null);
        }

        /** 返回指定策略有权重的全部因子（包含权重和强度）。 */
        private static Map<String, Object> factorsForStrategy(StockFactors factors, StrategyPlugin plugin) {
            var weights = plugin.factorWeights();
            var list = new java.util.ArrayList<Map<String, Object>>();
            // 按权重绝对值降序排列
            weights.entrySet().stream()
                .filter(e -> e.getValue() != 0)
                .sorted((a, b) -> Double.compare(Math.abs(b.getValue()), Math.abs(a.getValue())))
                .forEach(e -> {
                    var m = new LinkedHashMap<String, Object>();
                    Factor f = e.getKey();
                    double w = Math.round(e.getValue() * 1000) / 1000.0;
                    m.put("factor", f.name());
                    m.put("category", f.category().name());
                    m.put("weight", w);
                    m.put("intensity", factors.has(f) ? Math.round(factors.get(f) * 10) / 10.0 : null);
                    m.put("direction", w > 0 ? "正向" : w < 0 ? "负向" : "中性");
                    list.add(m);
                });
            return Map.of("count", list.size(), "items", list);
        }

        /** 返回核心里程碑因子摘要（AIGU + 技术 + 动量 + 资金）。 */
        private static Map<String, Object> factorsSummary(StockFactors factors) {
            var groups = new LinkedHashMap<String, Object>();
            for (var g : List.of(
                Map.entry("AIGU", List.of(Factor.ROADMAP, Factor.ACCUMULATION, Factor.REVERSAL,
                    Factor.PATTERN_123, Factor.COUNTER_STRIKE, Factor.VOL_PRICE_DIR)),
                Map.entry("技术", List.of(Factor.MACD_DIF, Factor.RSI, Factor.BOLL_PCT_B)),
                Map.entry("动量", List.of(Factor.MOMENTUM, Factor.PRICE52W, Factor.VOLUME)),
                Map.entry("质量底线", List.of(Factor.TRUE_PROFIT, Factor.STABILITY, Factor.DEBT))
            )) {
                var items = new LinkedHashMap<String, Double>();
                g.getValue().forEach(f -> {
                    if (factors.has(f)) items.put(f.name(), Math.round(factors.get(f) * 10) / 10.0);
                });
                if (!items.isEmpty()) groups.put(g.getKey(), items);
            }
            return groups;
        }
    }
}
