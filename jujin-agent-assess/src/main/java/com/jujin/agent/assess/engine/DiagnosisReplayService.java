package com.jujin.agent.assess.engine;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.assess.core.DiagnosisResult.Decision;
import com.jujin.agent.market.client.FundamentalsClient;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.storage.port.FundamentalStorePort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.NewsPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Runs diagnosis as-of each historical date, using only data available
 * up to that point. Requires {@link AnalyseGraph#diagnoseWithDate}.
 */
public final class DiagnosisReplayService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisReplayService.class);
    private static final int FORWARD_DAYS = 5;

    /**
     * 单次重放最大诊断交易日数 — LLM 重放成本防护：
     * 每交易日一次完整 39 节点 DAG ≈ 30 次付费 LLM 调用，30 天 ≈ 900 次。
     * 超出部分跳过并告警（避免 /api/backtest/{code} 无成本上限地跑数月）。
     */
    private static final int MAX_REPLAY_DAYS = 30;

    private final DiagnosisEngine diagnosisGraph;
    private final KlineReadPort klineStore;
    private final FundamentalsClient fundClient;
    private final NewsClient newsClient;
    private final FundamentalStorePort finDataStore;
    private final NewsPort newsCache;

    @Inject
    public DiagnosisReplayService(DiagnosisEngine diagnosisGraph, KlineReadPort klineStore,
                           FundamentalsClient fundClient, NewsClient newsClient,
                           FundamentalStorePort finDataStore, NewsPort newsCache) {
        this.diagnosisGraph = diagnosisGraph;
        this.klineStore = klineStore;
        this.fundClient = fundClient;
        this.newsClient = newsClient;
        this.finDataStore = finDataStore;
        this.newsCache = newsCache;
    }

    public record BacktestResult(
        LocalDate date, Decision decision, int confidence, int position,
        BigDecimal entryPrice, BigDecimal exitPrice, BigDecimal returnPct, boolean win
    ) {}

    public record BacktestStats(
        int totalRuns, int wins, int losses, double winRate,
        double avgReturn, double avgWinReturn, double avgLossReturn,
        List<BacktestResult> results
    ) {}

    /** StockIdentity 重载。 */
    public BacktestStats run(StockIdentity stock, LocalDate from, LocalDate to) {
        return run(stock.code(), stock.market(), from, to);
    }

    public BacktestStats run(String code, Market market, LocalDate from, LocalDate to) {
        try {
            var fi = fundClient.fetch(StockIdentity.of(code, market));
            if (!fi.isEmpty()) finDataStore.append(code, fi);
        } catch (Exception e) {
            LOG.warn("Backtest fundamentals cache seed failed for {}: {}", code, e.getMessage());
        }
        // Collect latest news to seed the cache (for subsequent backtest dates)
        try {
            var articles = newsClient.fetch(code, "", market);
            if (!articles.isEmpty()) {
                newsCache.append(code, articles, to);
                LOG.info("Backtest: seeded {} news articles for {}", articles.size(), code);
            }
        } catch (Exception e) {
            LOG.warn("Backtest news cache seed failed: {}", e.getMessage());
        }

        // Get all available K-line trading days in range + buffer
        var allBars = klineStore.query(code, market, from, to.plusDays(FORWARD_DAYS));
        if (allBars.isEmpty()) {
            LOG.warn("No K-line data for {} in range {}-{}", code, from, to);
            return new BacktestStats(0, 0, 0, 0, 0, 0, 0, List.of());
        }
        var priceIndex = new LinkedHashMap<LocalDate, KLineBar>();
        for (var bar : allBars) priceIndex.put(bar.date(), bar);
        var tradingDays = new ArrayList<>(priceIndex.keySet());

        List<BacktestResult> results = new ArrayList<>();
        int total = 0, wins = 0, losses = 0;
        double sumReturn = 0, sumWin = 0, sumLoss = 0;

        // 成本上限：只对范围内前 MAX_REPLAY_DAYS 个交易日跑 LLM 诊断
        int replayed = 0;
        for (int i = 0; i < tradingDays.size(); i++) {
            LocalDate date = tradingDays.get(i);
            if (date.isBefore(from) || date.isAfter(to)) continue;
            if (replayed >= MAX_REPLAY_DAYS) {
                LOG.warn("LLM replay capped at {} trading days for {} — remaining days skipped "
                    + "(成本防护：每交易日约 30 次 LLM 调用)", MAX_REPLAY_DAYS, code);
                break;
            }

            // Need enough future trading days for forward check
            int fwdIdx = i + FORWARD_DAYS;
            if (fwdIdx >= tradingDays.size()) continue;

            var entryBar = priceIndex.get(date);
            var exitBar = priceIndex.get(tradingDays.get(fwdIdx));
            if (entryBar == null || exitBar == null) continue;

            // Run diagnosis as-of this date
            DiagnosisResult signal;
            try {
                signal = diagnosisGraph.diagnoseWithDate(code, market, date);
            } catch (Exception e) {
                LOG.warn("Backtest failed for {} on {}: {}", code, date, e.getMessage());
                continue;
            }
            replayed++;
            Decision dec = signal.decision();

            // Forward return
            BigDecimal entry = entryBar.close();
            BigDecimal exit = exitBar.close();
            BigDecimal ret = exit.subtract(entry).divide(entry, 4, RoundingMode.HALF_UP);

            // 胜负判定：BUY/OVERWEIGHT 涨为赢、SELL/UNDERWEIGHT 跌为赢；
            // HOLD 只在实际上涨时计赢（修复"HOLD 恒判赢"导致的胜率虚高），
            // 平盘既不算赢也不算输（中性观察）。
            boolean win;
            boolean neutral = false;
            if (dec == Decision.BUY || dec == Decision.OVERWEIGHT) {
                win = ret.signum() > 0;
            } else if (dec == Decision.SELL || dec == Decision.UNDERWEIGHT) {
                win = ret.signum() < 0;
            } else {
                win = ret.signum() > 0;      // HOLD — 仅上涨算正确
                neutral = ret.signum() == 0; // 平盘中性
            }

            total++;
            if (win) { wins++; sumWin += ret.doubleValue(); }
            else if (!neutral) { losses++; sumLoss += ret.doubleValue(); }
            sumReturn += ret.doubleValue();

            results.add(new BacktestResult(date, dec,
                signal.confidence() != null ? signal.confidence().intValue() : 0,
                signal.position() != null ? signal.position().intValue() : 0,
                entry, exit, ret.multiply(BigDecimal.valueOf(100)), win));
        }

        return new BacktestStats(total, wins, losses,
            total > 0 ? (double) wins / total : 0,
            total > 0 ? sumReturn / total : 0,
            wins > 0 ? sumWin / wins : 0,
            losses > 0 ? sumLoss / losses : 0,
            results);
    }
}
