package com.jujin.agent.market.service;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.port.SectorRSPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cloud 板块 RS 加速度：用每日全市场快照聚合成行业日收益，再对比 000905。
 *
 * <p>通用口径：RS = 行业日收益 − 基准日收益，
 * 加速度 = 近 10 日平均 RS − 前序平均 RS，映射到 0–100（50 为中性）。
 * 数据来自宿主提供的 {@link SectorPerfPort}，local/cloud 各自绑定存储实现。
 */
public final class SectorRS implements SectorRSPort {

    private static final String BENCHMARK = "000905";
    private static final int MAX_HISTORY_DAYS = 70;
    private static final int RECENT_WINDOW = 10;
    private static final int MIN_DAYS = 10;
    private static final double ACCEL_RANGE = 0.05;

    private final SectorPerfPort perf;
    private final StockClassificationPort classification;
    private final KlineReadPort klines;
    private final ConcurrentHashMap<LocalDate, Map<String, Double>> cache =
        new ConcurrentHashMap<>();

    @Inject
    public SectorRS(SectorPerfPort perf, StockClassificationPort classification,
                         KlineReadPort klines) {
        this.perf = perf;
        this.classification = classification;
        this.klines = klines;
    }

    @Override
    public double getStockRSAccel(String code, LocalDate asOf) {
        if (code == null || code.isBlank()) return 50;
        var day = asOf != null ? asOf : MarketTime.today();
        var accel = cache.get(day);
        if (accel == null) {
            var computed = compute(day);
            // 数据尚未就绪时返回的空 map 不能永久缓存，否则当天数据补齐后仍永远返回中性 50。
            if (computed.isEmpty()) return 50;
            cache.put(day, computed);
            accel = computed;
        }
        if (accel.isEmpty()) return 50;

        var member = classification.of(code).orElse(null);
        if (member == null) return 50;
        var industry = find(accel, member.industry());
        return industry != null ? industry : 50;
    }

    private Map<String, Double> compute(LocalDate asOf) {
        Optional<SectorPerfPort.History> historyOpt = perf.history(asOf, MAX_HISTORY_DAYS);
        if (historyOpt.isEmpty()) return Map.of();
        var history = historyOpt.get();
        var benchmark = benchmarkReturns(history.baseDate(), asOf);
        if (benchmark.isEmpty()) return Map.of();

        var byIndustry = new HashMap<String, List<Integer>>();
        for (var e : history.index().entrySet()) {
            var member = classification.of(e.getKey()).orElse(null);
            if (member == null || member.industry().isBlank()) continue;
            byIndustry.computeIfAbsent(member.industry(), k -> new ArrayList<>())
                .add(e.getValue());
        }
        var out = new HashMap<String, Double>();
        for (var e : byIndustry.entrySet()) {
            var rs = new ArrayList<Double>();
            for (int d = 0; d < history.days(); d++) {
                double sum = 0;
                int n = 0;
                for (int col : e.getValue()) {
                    double r = history.returns()[d][col];
                    if (Double.isFinite(r)) {
                        sum += r;
                        n++;
                    }
                }
                if (n == 0) continue;
                var bench = benchmark.get(history.dates().get(d));
                if (bench == null) continue;
                rs.add(sum / n - bench);
            }
            var value = accel(rs);
            if (value != null) out.put(e.getKey(), value);
        }
        return Map.copyOf(out);
    }

    private static Double accel(List<Double> rs) {
        int n = rs.size();
        if (n < MIN_DAYS) return null;
        int recent = Math.min(RECENT_WINDOW, n / 3);
        if (recent < 5) recent = 5;
        int prior = n - recent;
        if (prior <= 0) return null;
        double recentSum = 0;
        for (int i = prior; i < n; i++) recentSum += rs.get(i);
        double priorSum = 0;
        for (int i = 0; i < prior; i++) priorSum += rs.get(i);
        double raw = recentSum / recent - priorSum / prior;
        double norm = 50 + (raw / ACCEL_RANGE) * 50;
        return Math.max(0, Math.min(100, norm));
    }

    private Map<LocalDate, Double> benchmarkReturns(LocalDate from, LocalDate to) {
        var bars = klines.queryIndex(BENCHMARK, Market.CN, KlinePeriod.DAILY, from, to);
        if (bars == null || bars.size() < 2) return Map.of();
        var out = new HashMap<LocalDate, Double>();
        for (int i = 1; i < bars.size(); i++) {
            double prev = bars.get(i - 1).close().doubleValue();
            double cur = bars.get(i).close().doubleValue();
            if (prev > 0) out.put(bars.get(i).date(), (cur - prev) / prev);
        }
        return out;
    }

    private static Double find(Map<String, Double> accel, String name) {
        if (name == null || name.isBlank()) return null;
        var exact = accel.get(name);
        if (exact != null) return exact;
        for (var e : accel.entrySet()) {
            if (e.getKey().contains(name) || name.contains(e.getKey())) return e.getValue();
        }
        return null;
    }
}
