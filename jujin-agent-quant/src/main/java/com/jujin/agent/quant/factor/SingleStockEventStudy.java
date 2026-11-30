package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.TreeMap;
import java.util.function.BiFunction;

/**
 * 单票事件研究 —— 一只股票在历史上触发某个艾古信号后，未来 5/20/60 个交易日发生了什么。
 *
 * <p><b>为什么需要它</b>：组合回测回答"这套策略整体赚不赚钱"，但回答不了
 * "这只票过去每次 R2 买点之后走势如何"。投研对话里后者更常见（"它上次出现这个形态
 * 后来涨了吗"），而现有 {@code run_backtest} 只接受组合策略、不能按单票+信号扫描。
 *
 * <p><b>口径</b>：
 * <ul>
 *   <li>事件定义 = {@link AiguRuleEngine} 在同一份日线上的决策（与选股/诊断同源）；</li>
 *   <li>收益 = 事件日收盘 → 第 N 个交易日收盘，不计费用与滑点；</li>
 *   <li>超额 = 个股收益 − 基准（000905）同窗口收益；</li>
 *   <li>MAE = 事件后 20 个交易日内最低价相对事件日收盘的最大不利幅度；</li>
 *   <li>胜率 = 前向收益为正的样本占比，不是概率。</li>
 * </ul>
 *
 * <p><b>边界</b>：只做描述统计，不做显著性检验；样本通常只有几次到几十次，
 * 结论天然不稳健。事件是规则引擎的回看结果，不含当时未知的基本面/公告。
 */
public final class SingleStockEventStudy {

    /** 支持的事件 id（aigu_buy = 任意 BUY 通道）。 */
    public static final List<String> EVENTS =
        List.of("r1", "r2", "r3", "r4", "r5", "r6", "r7", "aigu_buy");

    public static final int[] HORIZONS = {5, 20, 60};
    private static final int MIN_BARS = 60;

    private SingleStockEventStudy() {}

    /** 一次事件。前向字段在数据不足时为 null。 */
    public record EventResult(
        LocalDate date,
        double close,
        double strength,
        double stopLoss,
        String reason,
        Double fwd5,
        Double fwd20,
        Double fwd60,
        Double excess5,
        Double excess20,
        Double excess60,
        Double mae20
    ) {}

    /** 某个窗口的汇总。samples=0 时统计量为 NaN。 */
    public record HorizonStats(
        int horizon,
        int samples,
        double winRate,
        double mean,
        double median,
        int excessSamples,
        double meanExcess,
        double medianExcess
    ) {}

    /** 扫描结果。events 按日期升序；scanDays 是实际参与判定的交易日数。 */
    public record Result(
        String eventId,
        LocalDate from,
        LocalDate to,
        int scanDays,
        List<EventResult> events,
        List<HorizonStats> stats,
        int maeSamples,
        double meanMae,
        double medianMae
    ) {}

    /**
     * 跑一次单票事件研究。
     *
     * @param eventId   见 {@link #EVENTS}
     * @param bars      个股日线，需包含事件区间**之前**的回看窗口与之后的 60 根
     * @param benchmark 基准日线（000905），可为空列表（超额列将为 null）
     */
    public static Result run(String eventId, List<KLineBar> bars, List<KLineBar> benchmark,
                             LocalDate from, LocalDate to) {
        return run(eventId, bars, benchmark, from, to, AiguRuleEngine::decide);
    }

    /** 判定器可替换 —— 测试用它把"某日发生某信号"固定下来，不依赖形态识别的偶然性。 */
    static Result run(String eventId, List<KLineBar> bars, List<KLineBar> benchmark,
                      LocalDate from, LocalDate to,
                      BiFunction<List<KLineBar>, Integer, AiguDecision> decider) {
        if (eventId == null || !EVENTS.contains(eventId)) {
            throw new IllegalArgumentException("未知事件：" + eventId + "（可选：" + String.join(", ", EVENTS) + "）");
        }
        if (bars == null || bars.isEmpty()) return empty(eventId, from, to);
        if (from == null || to == null || from.isAfter(to)) {
            throw new IllegalArgumentException("事件区间无效：" + from + " → " + to);
        }

        var bench = indexByDate(benchmark);
        var events = new ArrayList<EventResult>();
        int scanDays = 0;

        for (int i = MIN_BARS - 1; i < bars.size(); i++) {
            var day = bars.get(i).date();
            if (day.isBefore(from)) continue;
            if (day.isAfter(to)) break;
            scanDays++;

            // 短历史按次新股口径（R6 适用 2–60 个交易日），否则 -1。
            int listed = i + 1 <= MIN_BARS ? i + 1 : -1;
            var decision = decider.apply(bars.subList(0, i + 1), listed);
            if (!matches(eventId, decision)) continue;

            double close = bars.get(i).close().doubleValue();
            Double f5 = forward(bars, i, 5);
            Double f20 = forward(bars, i, 20);
            Double f60 = forward(bars, i, 60);
            Double e5 = excess(bench, benchmark, bars, i, 5, f5);
            Double e20 = excess(bench, benchmark, bars, i, 20, f20);
            Double e60 = excess(bench, benchmark, bars, i, 60, f60);
            Double mae20 = mae(bars, i, 20);

            events.add(new EventResult(day, close, decision.strength(), decision.stopLoss(),
                decision.reason(), f5, f20, f60, e5, e20, e60, mae20));
        }

        var mae = maeStats(events);
        return new Result(eventId, from, to, scanDays, List.copyOf(events),
            stats(events), mae.samples(), mae.mean(), mae.median());
    }

    private record MaeStats(int samples, double mean, double median) {}

    // ── 事件匹配 ────────────────────────────────────────────

    static boolean matches(String eventId, AiguDecision d) {
        return switch (eventId) {
            case "aigu_buy" -> d.action() == AiguAction.BUY;
            case "r1" -> d.action() == AiguAction.AVOID && d.channel() == AiguChannel.R1;
            default -> d.action() == AiguAction.BUY
                && d.channel().name().equalsIgnoreCase(eventId);
        };
    }

    // ── 前向收益 ────────────────────────────────────────────

    static Double forward(List<KLineBar> bars, int idx, int horizon) {
        int j = idx + horizon;
        if (j >= bars.size()) return null;
        double base = bars.get(idx).close().doubleValue();
        double then = bars.get(j).close().doubleValue();
        if (base <= 0) return null;
        return then / base - 1;
    }

    static Double mae(List<KLineBar> bars, int idx, int horizon) {
        int j = idx + horizon;
        if (j >= bars.size()) return null;
        double base = bars.get(idx).close().doubleValue();
        if (base <= 0) return null;
        double low = Double.POSITIVE_INFINITY;
        for (int k = idx + 1; k <= j; k++) {
            low = Math.min(low, bars.get(k).low().doubleValue());
        }
        // MAE 的口径是"最大不利幅度"：从未跌破事件日收盘时记 0，而不是记成正数。
        return Double.isFinite(low) ? Math.min(0, low / base - 1) : null;
    }

    /** 基准同窗口收益：事件日与第 N 个交易日都取"不晚于该日"的最后一根基准。 */
    static Double excess(TreeMap<LocalDate, Integer> benchIdx, List<KLineBar> bench,
                         List<KLineBar> bars, int idx, int horizon, Double stockForward) {
        if (stockForward == null || benchIdx.isEmpty()) return null;
        int j = idx + horizon;
        if (j >= bars.size()) return null;
        var baseEntry = benchIdx.floorEntry(bars.get(idx).date());
        var thenEntry = benchIdx.floorEntry(bars.get(j).date());
        if (baseEntry == null || thenEntry == null) return null;
        double base = bench.get(baseEntry.getValue()).close().doubleValue();
        double then = bench.get(thenEntry.getValue()).close().doubleValue();
        if (base <= 0) return null;
        return stockForward - (then / base - 1);
    }

    // ── 汇总 ────────────────────────────────────────────────

    private static Result empty(String eventId, LocalDate from, LocalDate to) {
        var stats = new ArrayList<HorizonStats>();
        for (int h : HORIZONS) stats.add(new HorizonStats(h, 0, Double.NaN, Double.NaN,
            Double.NaN, 0, Double.NaN, Double.NaN));
        return new Result(eventId, from, to, 0, List.of(), List.copyOf(stats), 0,
            Double.NaN, Double.NaN);
    }

    private static List<HorizonStats> stats(List<EventResult> events) {
        var out = new ArrayList<HorizonStats>(HORIZONS.length);
        for (int h : HORIZONS) {
            var fwd = new ArrayList<Double>();
            var exc = new ArrayList<Double>();
            for (var e : events) {
                Double f = switch (h) {
                    case 5 -> e.fwd5();
                    case 20 -> e.fwd20();
                    default -> e.fwd60();
                };
                if (f != null) fwd.add(f);
                Double x = switch (h) {
                    case 5 -> e.excess5();
                    case 20 -> e.excess20();
                    default -> e.excess60();
                };
                if (x != null) exc.add(x);
            }
            int wins = 0;
            for (double f : fwd) if (f > 0) wins++;
            out.add(new HorizonStats(h, fwd.size(),
                fwd.isEmpty() ? Double.NaN : (double) wins / fwd.size(),
                mean(fwd), median(fwd), exc.size(), mean(exc), median(exc)));
        }
        return List.copyOf(out);
    }

    private static MaeStats maeStats(List<EventResult> events) {
        var maes = new ArrayList<Double>();
        for (var e : events) if (e.mae20() != null) maes.add(e.mae20());
        return new MaeStats(maes.size(), mean(maes), median(maes));
    }

    static double mean(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        double sum = 0;
        for (double x : xs) sum += x;
        return sum / xs.size();
    }

    static double median(List<Double> xs) {
        if (xs.isEmpty()) return Double.NaN;
        var sorted = new ArrayList<>(xs);
        sorted.sort(Comparator.naturalOrder());
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2;
    }

    static TreeMap<LocalDate, Integer> indexByDate(List<KLineBar> bars) {
        var map = new TreeMap<LocalDate, Integer>();
        if (bars == null) return map;
        for (int i = 0; i < bars.size(); i++) map.put(bars.get(i).date(), i);
        return map;
    }
}
