package com.jujin.agent.market.service;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.SnapshotMatrix;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 区间表现计算 —— 用每日全市场快照算每只股票的逐日收益，并派生出多窗口收益。
 *
 * <p><b>为什么不用个股 K 线循环</b>：5000 只 × 60 天要发 30 万次点查；
 * `daily_universe` 已经按日存了全市场收盘价，一次区间预加载即可，
 * 板块聚合只需要在内存里做数组/查表。
 *
 * <p><b>几个口径</b>：
 * <ul>
 *   <li>收益按收盘价，不复权（窗口内除权会造成跳空，板块级聚合里属于已知偏差）；</li>
 *   <li>停牌/缺数据的股票当天记 NaN，不参与该日聚合，也不补零；</li>
 *   <li>尾部常出现"只补了 1 只票"的半截交易日（盘中采集/单票刷新），
 *       按当日覆盖率达到区间最大值的 60% 才算完整交易日。</li>
 * </ul>
 */
public final class SectorPerformanceService implements SectorPerfPort {

    /** 单次最多回看的交易日数：再长就不该同步算（内存与耗时都线性增长）。 */
    public static final int MAX_WINDOW_DAYS = 60;
    /** 时间序列最多回看的天数（比单窗口略长，仍限制在可同步等待的范围）。 */
    public static final int MAX_HISTORY_DAYS = 120;

    private final MarketSnapshotPort snapshots;

    @Inject
    public SectorPerformanceService(MarketSnapshotPort snapshots) {
        this.snapshots = snapshots;
    }

    @Override
    public Optional<Result> compute(LocalDate endOrNull, int windowDays) {
        if (windowDays < 1 || windowDays > MAX_WINDOW_DAYS) {
            throw new IllegalArgumentException("window 必须在 1–" + MAX_WINDOW_DAYS + " 个交易日之间。");
        }
        return history(endOrNull, windowDays).map(h -> {
            var perf = new HashMap<String, Perf>(h.size() * 2);
            for (var e : h.index().entrySet()) {
                String code = e.getKey();
                Double latest = h.returnAt(h.days() - 1, code);
                Double window = h.windowReturn(e.getValue(), h.days());
                if (latest != null || window != null) perf.put(code, new Perf(latest, window));
            }
            return new Result(new Window(h.startFor(h.days()), h.dates().get(h.days() - 1)),
                Map.copyOf(perf), h.days());
        });
    }

    @Override
    public Optional<History> history(LocalDate endOrNull, int maxDays) {
        if (maxDays < 1 || maxDays > MAX_HISTORY_DAYS) {
            throw new IllegalArgumentException("history 天数必须在 1–" + MAX_HISTORY_DAYS + " 之间。");
        }
        LocalDate anchor = endOrNull != null ? endOrNull : MarketTime.today();
        // 多取日历天，覆盖周末/长假；120 个收益日约 260 个自然日。
        int calendarDays = Math.max(30, maxDays * 2 + 15);
        Map<LocalDate, SnapshotMatrix> all;
        try {
            all = snapshots.getAllChunkMatrices(anchor.minusDays(calendarDays), anchor);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (all == null || all.isEmpty()) return Optional.empty();

        var dates = new ArrayList<>(all.keySet());
        dates.sort(LocalDate::compareTo);
        if (endOrNull != null) dates.removeIf(d -> d.isAfter(endOrNull));
        if (dates.size() < 2) return Optional.empty();

        // 覆盖率过滤：尾部半截日不能当端点，也不能当窗口起点。
        int maxSize = 0;
        for (LocalDate d : dates) maxSize = Math.max(maxSize, all.get(d).size());
        int minCoverage = Math.max(1, (int) Math.ceil(maxSize * 0.6));
        var fullDays = new ArrayList<LocalDate>(dates.size());
        for (LocalDate d : dates) {
            if (all.get(d).size() >= minCoverage) fullDays.add(d);
        }
        if (fullDays.size() < 2) return Optional.empty();

        // 只保留最后 maxDays 个收益日（价格日比收益日多一天）。
        int from = Math.max(0, fullDays.size() - 1 - maxDays);
        LocalDate baseDate = fullDays.get(from);
        var returnDates = List.copyOf(fullDays.subList(from + 1, fullDays.size()));
        var endMatrix = all.get(fullDays.get(fullDays.size() - 1));
        if (endMatrix == null || endMatrix.size() == 0) return Optional.empty();

        var index = new HashMap<String, Integer>(endMatrix.size() * 2);
        for (int i = 0; i < endMatrix.size(); i++) index.put(endMatrix.codes()[i], i);

        double[][] returns = new double[returnDates.size()][endMatrix.size()];
        for (double[] row : returns) Arrays.fill(row, Double.NaN);

        for (int d = 0; d < returnDates.size(); d++) {
            var curr = all.get(fullDays.get(from + 1 + d));
            var prev = all.get(fullDays.get(from + d));
            if (curr == null || prev == null) continue;
            for (var e : index.entrySet()) {
                String code = e.getKey();
                int col = e.getValue();
                int ci = curr.indexOf(code);
                int pi = prev.indexOf(code);
                if (ci < 0 || pi < 0) continue;
                double c = curr.close()[ci];
                double p = prev.close()[pi];
                if (c > 0 && p > 0) returns[d][col] = c / p - 1;
            }
        }
        return Optional.of(new History(baseDate, returnDates, Map.copyOf(index), returns));
    }
}
