package com.jujin.agent.market.service;

import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.SnapshotMatrix;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 区间表现计算 —— 用每日全市场快照算每只股票的"最新日涨跌 + 窗口收益"。
 *
 * <p><b>为什么不用个股 K 线循环</b>：5000 只 × 20 天要发 10 万次点查；
 * `daily_universe` 已经按日存了全市场收盘价，一次区间预加载即可，
 * 板块聚合只需要在内存里做 map 查表。
 *
 * <p><b>口径</b>：收益按收盘价，不复权（窗口内除权会造成跳空，板块级聚合里
 * 属于已知偏差）；停牌/缺数据的股票不参与对应指标，不补零。
 */
public final class SectorPerformanceService implements SectorPerfPort {

    /** 单次最多回看的交易日数：再长就不该同步算（内存与耗时都线性增长）。 */
    public static final int MAX_WINDOW_DAYS = 60;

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
        LocalDate anchor = endOrNull != null ? endOrNull : LocalDate.now();
        // 多取日历天，覆盖周末/长假；窗口 60 日时约 135 个自然日。
        int calendarDays = Math.max(30, windowDays * 2 + 15);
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

        // 尾部常出现"只补了 1 只票"的半截交易日（盘中采集/单票刷新）。它会让
        // 板块统计只剩一两只成分，必须以覆盖率为准挑出完整交易日。
        int maxSize = 0;
        for (LocalDate d : dates) maxSize = Math.max(maxSize, all.get(d).size());
        int minCoverage = Math.max(1, (int) Math.ceil(maxSize * 0.6));
        var fullDays = new ArrayList<LocalDate>(dates.size());
        for (LocalDate d : dates) {
            if (all.get(d).size() >= minCoverage) fullDays.add(d);
        }
        if (fullDays.size() < 2) return Optional.empty();
        dates = fullDays;

        LocalDate end = dates.get(dates.size() - 1);
        var endMatrix = all.get(end);
        var prevMatrix = all.get(dates.get(dates.size() - 2));
        if (endMatrix == null || endMatrix.size() == 0) return Optional.empty();

        // 请求 20 日但只有 12 个交易日时，用全部可用区间，并如实返回 days=12。
        int sessions = Math.min(windowDays, dates.size() - 1);
        LocalDate start = dates.get(dates.size() - 1 - sessions);
        var startMatrix = all.get(start);
        if (startMatrix == null) return Optional.empty();

        var perf = new HashMap<String, Perf>(endMatrix.size() * 2);
        String[] codes = endMatrix.codes();
        double[] close = endMatrix.close();
        for (int i = 0; i < codes.length; i++) {
            double last = close[i];
            if (!(last > 0)) continue;
            Double latest = null;
            int pi = prevMatrix.indexOf(codes[i]);
            if (pi >= 0 && prevMatrix.close()[pi] > 0) {
                latest = last / prevMatrix.close()[pi] - 1;
            }
            Double window = null;
            int si = startMatrix.indexOf(codes[i]);
            if (si >= 0 && startMatrix.close()[si] > 0) {
                window = last / startMatrix.close()[si] - 1;
            }
            if (latest != null || window != null) perf.put(codes[i], new Perf(latest, window));
        }
        return Optional.of(new Result(new Window(start, end), Map.copyOf(perf), sessions));
    }
}
