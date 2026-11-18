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
 * 按历史日期逐日重跑完整诊断 DAG（LLM 历史重放）。
 *
 * <p>它回答的是"这套分析师在历史上会怎么判断"，**不是**组合回测：
 * 没有仓位、没有手续费、没有滑点，只有"每天的结论 vs 之后第 5 个交易日的涨跌"。
 * 两者同名过一段时间（都在 {@code /api/backtest} 下），已拆开：
 * quant 组合回测在 {@code /api/backtest/*}，本服务只服务 {@code /api/diagnosis-replay/*}。
 *
 * <p>成本极高：每交易日一次完整 DAG ≈ 27–30 次付费 LLM 调用。所以：
 * <ul>
 *   <li>单股最多 {@link #MAX_REPLAY_DAYS} 个交易日；</li>
 *   <li>一次提交的"股票数 × 交易日"总预算由上游 {@code DiagnosisReplayRunService} 控制；</li>
 *   <li>执行必须走异步 run（提交即返回），这里只提供逐日执行 + 取消回调。</li>
 * </ul>
 */
public final class DiagnosisReplayService implements DiagnosisReplayPort {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisReplayService.class);
    private static final int FORWARD_DAYS = 5;

    /**
     * 单次重放最大诊断交易日数 — LLM 重放成本防护：
     * 每交易日一次完整 DAG ≈ 30 次付费 LLM 调用，30 天 ≈ 900 次。
     * 超出部分跳过并告警（避免单股无成本上限地跑数月）。
     */
    public static final int MAX_REPLAY_DAYS = 30;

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

    public record ReplayResult(
        LocalDate date, Decision decision, int confidence, int position,
        BigDecimal entryPrice, BigDecimal exitPrice, BigDecimal returnPct, boolean win
    ) {}

    public record ReplayStats(
        int totalRuns, int wins, int losses, double winRate,
        double avgReturn, double avgWinReturn, double avgLossReturn,
        List<ReplayResult> results
    ) {}

    /** 一天的可执行计划：进入日 + 未来第 5 个交易日的出场价。 */
    private record PlannedDay(LocalDate date, KLineBar entry, KLineBar exit) {}

    /** StockIdentity 重载（无回调）。 */
    public ReplayStats run(StockIdentity stock, LocalDate from, LocalDate to) {
        return run(stock.code(), stock.market(), from, to, null);
    }

    /** 无回调重载（同步调用方/测试）。 */
    public ReplayStats run(String code, Market market, LocalDate from, LocalDate to) {
        return run(code, market, from, to, null);
    }

    @Override
    public int plannedDays(String code, Market market, LocalDate from, LocalDate to) {
        return plan(code, market, from, to).size();
    }

    @Override
    public ReplayStats run(String code, Market market, LocalDate from, LocalDate to, StepSink sink) {
        try {
            var fi = fundClient.fetch(StockIdentity.of(code, market));
            if (!fi.isEmpty()) finDataStore.append(code, fi);
        } catch (Exception e) {
            LOG.warn("Replay fundamentals cache seed failed for {}: {}", code, e.getMessage());
        }
        // Collect latest news to seed the cache (for subsequent backtest dates)
        try {
            var articles = newsClient.fetch(code, "", market);
            if (!articles.isEmpty()) {
                newsCache.append(code, articles, to);
                LOG.info("Replay: seeded {} news articles for {}", articles.size(), code);
            }
        } catch (Exception e) {
            LOG.warn("Replay news cache seed failed: {}", e.getMessage());
        }

        var plan = plan(code, market, from, to);
        if (plan.isEmpty()) {
            LOG.warn("No replayable trading days for {} in range {}-{}", code, from, to);
            return new ReplayStats(0, 0, 0, 0, 0, 0, 0, List.of());
        }
        int totalPlanned = plan.size();

        List<ReplayResult> results = new ArrayList<>();
        int total = 0, wins = 0, losses = 0;
        double sumReturn = 0, sumWin = 0, sumLoss = 0;

        for (int i = 0; i < totalPlanned; i++) {
            var day = plan.get(i);
            if (sink != null && !sink.beforeDay(i, totalPlanned, day.date())) {
                LOG.info("Replay stopped at {}/{} for {} (cancelled)", i, totalPlanned, code);
                break;
            }

            // Run diagnosis as-of this date
            DiagnosisResult signal;
            try {
                signal = diagnosisGraph.diagnoseWithDate(code, market, day.date());
            } catch (Exception e) {
                LOG.warn("Replay diagnosis failed for {} on {}: {}", code, day.date(), e.getMessage());
                continue;
            }
            Decision dec = signal.decision();

            // Forward return
            BigDecimal entry = day.entry().close();
            BigDecimal exit = day.exit().close();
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

            results.add(new ReplayResult(day.date(), dec,
                signal.confidence() != null ? signal.confidence().intValue() : 0,
                signal.position() != null ? signal.position().intValue() : 0,
                entry, exit, ret.multiply(BigDecimal.valueOf(100)), win));

            if (sink != null) sink.afterDay(i + 1, totalPlanned, day.date());
        }

        return new ReplayStats(total, wins, losses,
            total > 0 ? (double) wins / total : 0,
            total > 0 ? sumReturn / total : 0,
            wins > 0 ? sumWin / wins : 0,
            losses > 0 ? sumLoss / losses : 0,
            results);
    }

    /**
     * 计划可重放的日期 —— **只读 K 线，不调 LLM**。
     *
     * <p>与 {@link #run} 的循环口径必须逐字一致，否则提交时的预算估算会骗人。
     */
    private List<PlannedDay> plan(String code, Market market, LocalDate from, LocalDate to) {
        var allBars = klineStore.query(code, market, from, to.plusDays(FORWARD_DAYS));
        if (allBars.isEmpty()) return List.of();
        var priceIndex = new LinkedHashMap<LocalDate, KLineBar>();
        for (var bar : allBars) priceIndex.put(bar.date(), bar);
        var tradingDays = new ArrayList<>(priceIndex.keySet());

        var out = new ArrayList<PlannedDay>();
        for (int i = 0; i < tradingDays.size() && out.size() < MAX_REPLAY_DAYS; i++) {
            LocalDate date = tradingDays.get(i);
            if (date.isBefore(from) || date.isAfter(to)) continue;

            // Need enough future trading days for forward check
            int fwdIdx = i + FORWARD_DAYS;
            if (fwdIdx >= tradingDays.size()) continue;

            var entryBar = priceIndex.get(date);
            var exitBar = priceIndex.get(tradingDays.get(fwdIdx));
            if (entryBar == null || exitBar == null) continue;
            out.add(new PlannedDay(date, entryBar, exitBar));
        }
        return out;
    }
}
