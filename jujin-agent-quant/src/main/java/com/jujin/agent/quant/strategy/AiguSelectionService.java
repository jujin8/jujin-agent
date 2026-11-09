package com.jujin.agent.quant.strategy;

import com.jujin.agent.data.db.MarketDailyStore;
import com.jujin.agent.data.db.PrecomputedFactorStore.MarketContextRow;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.GateContext;
import com.jujin.agent.quant.score.BatchScoringService;

/**
 * 艾古选股 — 把<b>实际买入条件</b>（{@link AiguPattern} 五条件合取）并入选股输出。
 *
 * <p>问题：{@code /api/batch/scores?strategy=aigu} 过去只按 {@code aiguScore ≥ 50} 过滤，
 * 给的是<b>分数排名</b>，不是"策略会买的名单"——两者差着逆击/空头/路线图/基本面四道闸。
 * 只给分数不给理由的名单是不可行动的：用户无法判断该买哪只、为什么这只没进名单。
 *
 * <p>本服务给出两份清单：
 * <ul>
 *   <li><b>selected</b> — 五条件合取<b>全部通过</b>者（策略真正会买的形态标的），
 *       按策略排序（与回测同一路径）取前 N；</li>
 *   <li><b>rejected</b> — 分数最高但<b>没过形态闸</b>者，逐条给出未满足的条件名
 *       （"多头逆击""空头杀伤"…）——直接回答"为什么这只没被选中"。</li>
 * </ul>
 *
 * <p>门槛随市场状态变化：弱势区（基准 60 日回撤 &gt; 15% 或择时分 &lt; 35）门槛
 * <b>不降反升</b>（50 → 55），与回测 {@code AiguStrategy.assess} 完全同口径。
 *
 * <p><b>口径说明</b>：本服务给的是<b>候选池</b>，不含"已持仓"排除与实际下单
 * （回测里由 PortfolioConstruction 处理）——持仓信息不在评分服务这一层。
 */
public final class AiguSelectionService {

    private final BatchScoringService batchService;
    private final MarketDailyStore marketStore;

    @Inject
    public AiguSelectionService(BatchScoringService batchService, MarketDailyStore marketStore) {
        this.batchService = batchService;
        this.marketStore = marketStore;
    }

    /**
     * 门槛上下文 — 弱势区判定依据、生效门槛、数据日期。
     *
     * @param date         请求的评分日期
     * @param weakZone     是否弱势区
     * @param gate         生效门槛（常态 50 / 弱势区 55）
     * @param contextDate  市场上下文的实际日期（缺当日上下文时为最近的前置日期，可为 null）
     * @param timingScore  择时分（可为 null = 无市场上下文）
     * @param drawdown60d  基准 60 日回撤（可为 null = 无市场上下文）
     */
    public record GateContext(LocalDate date, boolean weakZone, double gate,
                              LocalDate contextDate, Double timingScore, Double drawdown60d) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("weakZone", weakZone);
            m.put("gate", gate);
            m.put("contextDate", contextDate != null ? contextDate.toString() : null);
            m.put("timingScore", timingScore);
            m.put("drawdown60d", drawdown60d);
            return m;
        }
    }

    /**
     * 选股条目 — 评分快照 + 未满足的买入条件（空列表 = 形态通过）。
     */
    public record Entry(StockScore score, List<String> failed) {
        public Map<String, Object> toJson() {
            var m = score.toJson();
            m.put("aiguPattern", failed.isEmpty());
            m.put("aiguFail", failed);
            return m;
        }
    }

    /**
     * 选股结果。
     *
     * @param considered 参与筛选的股票数（aiguScore ≥ 50 的候选池）
     * @param passed     五条件合取全部通过的股票数
     * @param mode       门控模式（CURRENT=现行 / BASE_REVERSAL=基座反转 / NEW_HIGH_BASE=新高+横盘）
     */
    public record AiguSelection(LocalDate date, AiguPattern.Mode mode, GateContext gate,
                                int considered, int passed,
                                List<Entry> selected, List<Entry> rejected) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("mode", mode != null ? mode.name() : "CURRENT");
            m.put("modeLabel", mode != null ? mode.label() : "现行门控");
            m.put("gate", gate.gate());
            m.put("weakZone", gate.weakZone());
            m.put("contextDate", gate.contextDate() != null ? gate.contextDate().toString() : null);
            m.put("timingScore", gate.timingScore());
            m.put("drawdown60d", gate.drawdown60d());
            m.put("considered", considered);
            m.put("passed", passed);
            m.put("selected", selected.stream().map(Entry::toJson).toList());
            m.put("rejected", rejected.stream().map(Entry::toJson).toList());
            return m;
        }
    }

    /**
     * 某日生效门槛 — 优先当日市场上下文；缺当日则取最近一个 ≤ 当日；
     * 全缺时按常态门槛（50）处理并把 contextDate 留空（不假装有依据）。
     */
    public GateContext gateFor(LocalDate date) {
        MarketContextRow ctx = marketStore.getMarketContext(date).orElse(null);
        LocalDate ctxDate = ctx != null ? date : null;
        if (ctx == null) {
            var contexts = marketStore.getAllMarketContexts(date.minusDays(45), date);
            var latest = contexts.entrySet().stream()
                .filter(e -> !e.getKey().isAfter(date))
                .max(Map.Entry.comparingByKey());
            if (latest.isPresent()) {
                var e = latest.get();
                ctx = e.getValue();
                ctxDate = e.getKey();
            }
        }
        boolean weak = ctx != null && AiguPattern.weakZone(ctx.drawdown60d(), ctx.timingScore());
        return new GateContext(date, weak, AiguPattern.gate(weak), ctxDate,
            ctx != null ? ctx.timingScore() : null,
            ctx != null ? ctx.drawdown60d() : null);
    }

    /**
     * 实际可买清单 — 五条件合取通过者 + 分数最高但被闸门拦下者（附原因）。
     *
     * @param limit 清单长度（selected 与 rejected 各取前 limit）
     */
    public AiguSelection select(LocalDate date, int limit) {
        return select(date, limit, AiguPattern.Mode.CURRENT);
    }

    /**
     * 实际可买清单 — 五条件合取通过者 + 分数最高但被闸门拦下者（附原因）。
     *
     * @param limit 清单长度（selected 与 rejected 各取前 limit）
     * @param mode  门控模式（CURRENT=现行；BASE_REVERSAL=基座反转；NEW_HIGH_BASE=新高+横盘）
     */
    public AiguSelection select(LocalDate date, int limit, AiguPattern.Mode mode) {
        // strategy="aigu"：aiguScore≥50 预筛 + 按 aigu 排序（与回测同一路径）。
        // 预筛不会误杀——形态门槛最低也是 50。
        var scores = batchService.queryScores(date, 0, "aigu");
        return assemble(date, scores, limit, gateFor(date), mode);
    }

    /**
     * 组装清单（纯逻辑，便于单测）。
     *
     * @param scores 已按策略排名的候选（分数降序）
     */
    public static AiguSelection assemble(LocalDate date, List<StockScore> scores, int limit,
                                         GateContext gate) {
        return assemble(date, scores, limit, gate, AiguPattern.Mode.CURRENT);
    }

    /** 组装清单（模式化）。 */
    public static AiguSelection assemble(LocalDate date, List<StockScore> scores, int limit,
                                         GateContext gate, AiguPattern.Mode mode) {
        var selected = new ArrayList<Entry>();
        var rejected = new ArrayList<Entry>();
        int passed = 0;
        for (var s : scores) {
            var failed = AiguPattern.failures(s, gate.gate(), mode);
            if (failed.isEmpty()) {
                passed++;
                if (selected.size() < limit) {
                    selected.add(new Entry(s, List.of()));
                }
            } else if (rejected.size() < limit) {
                rejected.add(new Entry(s, failed));
            }
        }
        return new AiguSelection(date, mode, gate, scores.size(), passed,
            List.copyOf(selected), List.copyOf(rejected));
    }
}
