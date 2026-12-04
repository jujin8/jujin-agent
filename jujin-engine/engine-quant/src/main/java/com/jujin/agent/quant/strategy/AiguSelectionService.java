package com.jujin.agent.quant.strategy;

import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.UniverseFilter;
import com.jujin.agent.quant.factor.AiguAction;
import com.jujin.agent.quant.factor.AiguChannel;
import com.jujin.agent.quant.factor.AiguDecision;
import com.jujin.agent.quant.factor.AiguRuleEngine;
import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.TradingCalendar;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 艾古选股 —— <b>规则优先</b>：先扫全市场跑 R1–R8，再排序；不再用
 * {@code aiguScore≥50} 做前置门槛。
 *
 * <p>旧实现是“评分优先”：{@code queryScores(..., "aigu")} 先按 aiguScore 过滤，
 * 再做五条件；R2 一票通过但综合分不高的股票会被系统性漏掉。现在评分只做
 * 同通道内的 tie-breaker/展示，缺失评分也不会漏掉规则买点。
 *
 * <p>排序：R5 &gt; R2 &gt; R4 &gt; R3 &gt; R6 &gt; R7；同通道按 signal strength，
 * 再按 aiguScore，再按代码。R1/风险否决只进 rejected，不买；R8 只观察。
 *
 * <p><b>边界</b>：本服务只出候选清单，不含持仓排除与实际下单；交易层后续
 * 必须复用 {@link AiguRuleEngine}，避免选股/回测两套口径。
 */
public final class AiguSelectionService {

    private final BatchScoringService batchService;
    private final MarketSnapshotPort marketStore;
    private final StockCatalogPort stockInfo;
    private final KlineReadPort klineStore;

    @Inject
    public AiguSelectionService(BatchScoringService batchService,
                                MarketSnapshotPort marketStore,
                                StockCatalogPort stockInfo,
                                KlineReadPort klineStore) {
        this.batchService = batchService;
        this.marketStore = marketStore;
        this.stockInfo = stockInfo;
        this.klineStore = klineStore;
    }

    /** 测试扫描逻辑用：只依赖 K 线端口。 */
    AiguSelectionService(KlineReadPort klineStore) {
        this(null, null, null, klineStore);
    }

    /**
     * 门槛上下文 — 继续保留给 API 兼容/展示，但规则优先选股**不再用它过滤**。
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

    /** 扫描得到的一只候选：身份、可选评分、规则决策。 */
    public record Candidate(StockIdentity identity, StockScore score, AiguDecision decision) {}

    /** 选股条目 — 决策与未买入原因。 */
    public record Entry(String code, String name, StockScore score,
                        AiguDecision decision, List<String> failed) {
        public Map<String, Object> toJson() {
            var m = score.toJson();
            m.put("code", code);
            m.put("name", name);
            m.put("aiguPattern", decision.action() == AiguAction.BUY);
            m.put("aiguFail", failed);
            return m;
        }
    }

    /**
     * 选股结果。
     *
     * @param considered 通过 ST 过滤后参与扫描的数量（含 dataSkipped）
     * @param passed     BUY 总数（不受 limit 截断）
     * @param avoided    AVOID 数（R1/风险否决）
     * @param watching   WATCH 数（R8）
     * @param dataSkipped K 线不足/停牌/非次新短历史等跳过数
     */
    public record AiguSelection(LocalDate date, GateContext gate,
                                int considered, int passed, int avoided, int watching,
                                int dataSkipped,
                                List<Entry> selected, List<Entry> rejected) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("gate", gate.gate());
            m.put("weakZone", gate.weakZone());
            m.put("contextDate", gate.contextDate() != null ? gate.contextDate().toString() : null);
            m.put("timingScore", gate.timingScore());
            m.put("drawdown60d", gate.drawdown60d());
            m.put("ruleEngine", "aigu-r1-r8-v1");
            m.put("gateApplied", false);
            m.put("considered", considered);
            m.put("passed", passed);
            m.put("avoided", avoided);
            m.put("watching", watching);
            m.put("dataSkipped", dataSkipped);
            m.put("selected", selected.stream().map(Entry::toJson).toList());
            m.put("rejected", rejected.stream().map(Entry::toJson).toList());
            return m;
        }
    }

    /** 扫描结果：候选 + 被数据/宇宙条件跳过的数量。 */
    record ScanResult(List<Candidate> candidates, int dataSkipped) {}

    /**
     * 某日生效门槛 — 仅保留给 API 兼容/展示；不再参与规则优先选股过滤。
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
     * 规则优先选股：全市场扫描 R1–R8，评分只做 tie-breaker。
     */
    public AiguSelection select(LocalDate date, int limit) {
        // 关键：strategy=null，不做 aiguScore≥50 过滤；评分仅用于展示/排序。
        var scoreMap = batchService.queryScores(date, 0, null).stream()
            .collect(Collectors.toMap(StockScore::code, s -> s, (a, b) -> a));
        var scan = scanCandidates(date, stockInfo.allCn(), scoreMap);
        return assemble(date, scan.candidates(), limit, gateFor(date), scan.dataSkipped());
    }

    /**
     * 扫描候选（包可见，便于用 fake KlineReadPort 测试）。
     *
     * <p>用已加载的 500 日 bars 做宇宙判断，避免 DefaultFilter 再查 365/40 日：
     * 常规股要求 ≥60 根、最近有交易、近 20 日均额 &gt;1000 万；次新股按
     * 2–60 个交易日走 R6 路径，不套用 60 日 {@code isTradeable}。
     */
    ScanResult scanCandidates(LocalDate date, List<StockIdentity> identities,
                              Map<String, StockScore> scores) {
        var out = new ArrayList<Candidate>();
        int dataSkipped = 0;
        var filter = UniverseFilter.defaultFilter();
        for (var id : identities) {
            var name = id.name();
            if (name == null || name.isBlank() || filter.isStStock(name)) continue;

            var bars = klineStore.query(id.code(), Market.CN, KlinePeriod.DAILY,
                date.minusDays(500), date);
            if (bars == null || bars.isEmpty()) {
                dataSkipped++;
                continue;
            }
            int listed = listedTradingDays(id.code(), date, bars);
            if (!eligible(bars, date, listed)) {
                dataSkipped++;
                continue;
            }
            var decision = AiguRuleEngine.decide(bars, listed);
            var score = scores.get(id.code());
            out.add(new Candidate(id, score != null ? score : zeroScore(id), decision));
        }
        return new ScanResult(List.copyOf(out), dataSkipped);
    }

    /**
     * 上市交易日数：bars &gt;60 视为老股（返回 -1，R6 不激活）；bars ≤60 时用
     * 最早 K 线确认是否真的次新股，防止“数据缺失的短历史”被误判成 IPO。
     */
    private int listedTradingDays(String code, LocalDate date, List<KLineBar> bars) {
        if (bars.size() > 60) return -1;
        var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
        if (earliest.isEmpty()) return -1;
        // 用最早 K 线判断“是不是真的次新股”；真正上市天数用 bars.size()
        //（bars 是交易日序列，比按自然日折算更贴近 R6 的上市交易日口径）。
        int calendarTrading = TradingCalendar.tradingDaysBetween(earliest.get(), date);
        if (calendarTrading > 60) return -1;
        return bars.size();
    }

    private boolean eligible(List<KLineBar> bars, LocalDate date, int listed) {
        var last = bars.get(bars.size() - 1).date();
        if (last.isBefore(date.minusDays(10))) return false;

        // 次新股：2–60 个交易日；不套用 60 日 isTradeable，也不要求 20 日流动性。
        if (listed >= 2 && listed <= 60) return true;

        // 常规股：至少 60 根 K 线 + 近 20 日均成交额 >1000 万元（amount 单位为万元）。
        if (bars.size() < 60) return false;
        double sum = 0;
        int n = 0;
        int found = 0;
        for (int i = bars.size() - 1; i >= 0 && found < 20; i--) {
            var b = bars.get(i);
            if (b.date().isAfter(date)) continue;
            found++;
            double amount = b.amount() != null ? b.amount().doubleValue() : 0;
            if (amount > 0) {
                sum += amount;
                n++;
            }
        }
        return found >= 20 && n >= 10 && sum / n > 1000;
    }

    /**
     * 纯组装：selected 只收 BUY；rejected 收 AVOID/WATCH，不收 NONE；
     * limit 只截断清单，不截断 passed。
     */
    public static AiguSelection assemble(LocalDate date, List<Candidate> candidates,
                                         int limit, GateContext gate, int dataSkipped) {
        int cap = Math.max(0, limit);
        var buys = candidates.stream()
            .filter(c -> c.decision().action() == AiguAction.BUY)
            .sorted(BUY_ORDER)
            .toList();
        var rejected = candidates.stream()
            .filter(c -> c.decision().action() == AiguAction.AVOID
                || c.decision().action() == AiguAction.WATCH)
            .sorted(REJECT_ORDER)
            .toList();
        int avoided = (int) candidates.stream()
            .filter(c -> c.decision().action() == AiguAction.AVOID).count();
        int watching = (int) candidates.stream()
            .filter(c -> c.decision().action() == AiguAction.WATCH).count();
        return new AiguSelection(date, gate, candidates.size() + dataSkipped,
            buys.size(), avoided, watching, dataSkipped,
            buys.stream().limit(cap).map(AiguSelectionService::entry).toList(),
            rejected.stream().limit(cap).map(AiguSelectionService::entry).toList());
    }

    /** 兼容旧测试/调用方的两参入口：默认没有数据跳过。 */
    public static AiguSelection assemble(LocalDate date, List<Candidate> candidates,
                                         int limit, GateContext gate) {
        return assemble(date, candidates, limit, gate, 0);
    }

    private static Entry entry(Candidate c) {
        List<String> failed = c.decision().action() == AiguAction.BUY
            ? List.of() : List.of(c.decision().reason());
        var score = c.score() != null ? c.score() : zeroScore(c.identity());
        return new Entry(c.identity().code(), c.identity().name(),
            score, c.decision(), failed);
    }

    private static StockScore zeroScore(StockIdentity id) {
        return new StockScore(id.code(), id.name(), "",
            0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
            50, 0, 0, 0, 0, 0, 0);
    }

    private static final Comparator<Candidate> BUY_ORDER =
        Comparator.comparingInt((Candidate c) -> channelRank(c.decision().channel()))
            .thenComparing(Comparator.comparingDouble(
                (Candidate c) -> c.decision().strength()).reversed())
            .thenComparing(Comparator.comparingDouble(
                (Candidate c) -> c.score() != null ? c.score().aiguScore() : 0).reversed())
            .thenComparing(c -> c.identity().code());

    private static final Comparator<Candidate> REJECT_ORDER =
        Comparator.comparingInt((Candidate c) -> rejectRank(c.decision()))
            .thenComparing(Comparator.comparingDouble(
                (Candidate c) -> c.decision().strength()).reversed())
            .thenComparing(Comparator.comparingDouble(
                (Candidate c) -> c.score() != null ? c.score().aiguScore() : 0).reversed())
            .thenComparing(c -> c.identity().code());

    private static int channelRank(AiguChannel channel) {
        return switch (channel) {
            case R5 -> 1;
            case R2 -> 2;
            case R4 -> 3;
            case R3 -> 4;
            case R6 -> 5;
            case R7 -> 6;
            default -> 99;
        };
    }

    private static int rejectRank(AiguDecision d) {
        if (d.action() == AiguAction.AVOID && d.channel() == AiguChannel.R1) return 0;
        if (d.action() == AiguAction.AVOID) return 1;
        if (d.action() == AiguAction.WATCH) return 2;
        return 3;
    }
}
