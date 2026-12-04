package com.jujin.agent.quant.precompute;

import com.jujin.agent.market.index.StockCatalogPort;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.KlineReadPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 预计算前的数据就绪探针 —— 只读，不写任何表、不触发采集。
 *
 * <p>从 {@link FactorPrecomputeService} 抽出。它回答的是"这次预计算会不会缺数据、
 * 哪些因子会因为数据依赖被跳过"，与"怎么算"无关；抽出来后既能被 /api/precompute/readiness
 * 直接用，也能在数据运维工具里复用，而不必构造整条预计算流水线。
 */
final class PrecomputeReadinessProbe {

    private static final Logger LOG = LoggerFactory.getLogger(PrecomputeReadinessProbe.class);

    private final StockCatalogPort stockInfoIndex;
    private final KlineReadPort klineStore;
    private final FundamentalPort finDataStore;

    PrecomputeReadinessProbe(StockCatalogPort stockInfoIndex, KlineReadPort klineStore,
                             FundamentalPort finDataStore) {
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
    }

    /**
     * 预计算前检查基础数据就绪状态。
     * 扫描所有因子的数据依赖（K线/基本面/打板缓存），
     * 报告覆盖缺口并给出修复建议。
     *
     * @param from 回测起始日期（含）
     * @param to   回测截止日期（含）
     * @return 就绪报告
     */
    PrecomputeReadinessReport check(LocalDate from, LocalDate to) {
        var issues = new ArrayList<String>();
        var tradingDays = PrecomputeCalendar.tradingDays(from, to);
        if (tradingDays.isEmpty()) {
            return new PrecomputeReadinessReport(false, List.of("日期范围内无交易日"), Map.of(), Map.of());
        }
        LocalDate firstDay = tradingDays.get(0);
        // 给 5 天缓冲：周末+数据采集延迟可能导致最新K线比to参数早几天
        LocalDate lastDay = tradingDays.get(tradingDays.size() - 1).minusDays(5);

        // ── K 线覆盖率（随机抽样 50 只 + 诊断日志）──
        var allCodes = stockInfoIndex.allCnCodes();
        var sampled = new ArrayList<>(allCodes);
        java.util.Collections.shuffle(sampled);
        int klineOk = 0, klineTotal = Math.min(50, sampled.size());
        int fileNotFound = 0, rangeFail = 0, ioError = 0;
        for (int i = 0; i < klineTotal; i++) {
            try {
                var code = sampled.get(i);
                var earliest = klineStore.earliestDate(code, Market.CN, KlinePeriod.DAILY);
                var latest = klineStore.latestDate(code, Market.CN, KlinePeriod.DAILY);
                if (earliest.isEmpty() || latest.isEmpty()) {
                    fileNotFound++;
                    if (i < 3) LOG.debug("K线文件缺失: {}", code);
                    continue;
                }
                var enoughHistory = earliest.get().isBefore(firstDay)
                    || klineStore.count(code, Market.CN, KlinePeriod.DAILY) >= 250;
                if (!enoughHistory || latest.get().isBefore(lastDay)) {
                    rangeFail++;
                    if (i < 3) LOG.debug("K线范围不足: {} [{}, {}] need [{}, {}]",
                        code, earliest.get(), latest.get(), firstDay, lastDay);
                    continue;
                }
                klineOk++;
            } catch (Exception e) {
                ioError++;
                if (ioError <= 2) LOG.warn("K线读取异常 ({}): {}", sampled.get(i), e.getMessage());
            }
        }
        boolean klineReady = klineOk >= klineTotal * 0.9;
        if (!klineReady) {
            issues.add(String.format("K线覆盖率 %d/%d (文件缺失%d 范围不足%d IO异常%d)",
                klineOk, klineTotal, fileNotFound, rangeFail, ioError));
        }

        // ── 基本面覆盖率（抽样 5 个交易日）──
        int fundOk = 0, fundTotal = 0;
        try {
            int step = Math.max(1, tradingDays.size() / 5);
            for (int i = 0; i < tradingDays.size() && fundTotal < 5; i += step) {
                fundTotal++;
                // 抽样 10 只股票查该日是否有基本面数据（fin_data 按季度存，查最近季度即可）
                int codeSample = Math.min(10, allCodes.size());
                int hasFund = 0;
                for (int j = 0; j < codeSample; j++) {
                    var lines = finDataStore.queryHistory(allCodes.get(j), tradingDays.get(i), 365, 1);
                    if (!lines.isEmpty()) hasFund++;
                }
                if (hasFund >= codeSample * 0.5) fundOk++;
            }
        } catch (Exception e) {
            LOG.debug("Fundamental readiness check failed: {}", e.getMessage());
        }
        boolean fundReady = fundOk >= fundTotal * 0.8;
        if (!fundReady && fundTotal > 0) {
            issues.add(String.format("基本面数据覆盖率 %d/%d（需≥80%%），请调用 POST /api/data/collect",
                fundOk, fundTotal));
        }

        // ── 按因子 DataDep 分类 ──
        var readyFactors = new ArrayList<Factor>();
        var skippedFactors = new ArrayList<Factor>();
        for (Factor f : Factor.values()) {
            var deps = f.dataDeps();
            if (deps == null) {
                LOG.warn("Factor.{} 未注册 DataDep，将跳过", f.name());
                skippedFactors.add(f);
                continue;
            }
            boolean ok = true;
            StringBuilder skipReason = new StringBuilder();
            if (deps.contains(Factor.DataDep.KLINE) && !klineReady) {
                ok = false; skipReason.append("K线不足 ");
            }
            if (deps.contains(Factor.DataDep.FUNDAMENTALS) && !fundReady) {
                ok = false; skipReason.append("基本面不足 ");
            }
            if (deps.contains(Factor.DataDep.LIMIT_UP_CACHE)) {
                ok = false; skipReason.append("打板缓存(precompute自动跳过) ");
            }
            if (deps.contains(Factor.DataDep.REALTIME_ONLY)) {
                ok = false; skipReason.append("仅实时可用 ");
            }
            if (ok) readyFactors.add(f);
            else skippedFactors.add(f);
        }

        if (!issues.isEmpty() || !skippedFactors.isEmpty()) {
            LOG.info("=== Precompute Readiness [{}, {}] ===", from, to);
            LOG.info("  K线: {} (抽样 {} 只, 覆盖 {} 只)", klineReady ? "✅" : "❌", klineTotal, klineOk);
            LOG.info("  基本面: {} (抽样 {} 日)", fundReady ? "✅" : "❌", fundTotal);
            LOG.info("  可算因子: {} 个", readyFactors.size());
            if (!skippedFactors.isEmpty()) {
                var names = skippedFactors.stream().map(Enum::name).toList();
                LOG.info("  跳过因子: {}", String.join(", ", names));
            }
            for (String issue : issues) LOG.warn("  ⚠ {}", issue);
        }

        return new PrecomputeReadinessReport(klineReady && fundReady, List.copyOf(issues),
            Map.copyOf(buildFactorMap(readyFactors, true)),
            Map.copyOf(buildFactorMap(skippedFactors, false)));
    }

    private static Map<String, Boolean> buildFactorMap(List<Factor> factors, boolean ready) {
        return factors.stream().collect(java.util.stream.Collectors.toMap(
            Enum::name, f -> ready, (a, b) -> a, java.util.LinkedHashMap::new));
    }
}
