package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.MarketContextRow;
import com.jujin.agent.storage.port.MarketSnapshotPort;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.factor.TimingScoreUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 每日市场上下文（基准指数择时分 + 回撤 + 趋势 + 板块热度）—— 全市场一份，与个股无关。
 *
 * <p>从 {@link FactorPrecomputeService} 抽出。与个股计算的分工很清楚：
 * 这里每日期只产一行 {@link MarketContextRow}，个股路径每个股票×交易日产一行因子。
 * 板块热度按日取历史快照（不是"最新快照写全部历史"），这条口径改动过，单独成类便于评审。
 */
final class MarketContextPrecomputer {

    private static final Logger LOG = LoggerFactory.getLogger(MarketContextPrecomputer.class);

    private final KlineReadPort klineStore;
    private final MarketSnapshotPort marketStore;
    private final SectorHeatService sectorHeatService;

    MarketContextPrecomputer(KlineReadPort klineStore, MarketSnapshotPort marketStore,
                             SectorHeatService sectorHeatService) {
        this.klineStore = klineStore;
        this.marketStore = marketStore;
        this.sectorHeatService = sectorHeatService;
    }

    void precompute(LocalDate from, LocalDate to) {
        LOG.info("Precomputing market context [{}, {}]...", from, to);
        var tradingDays = PrecomputeCalendar.tradingDays(from, to);
        if (tradingDays.isEmpty()) return;

        // 串行计算（SQLite 连接池很小，VT 并发会撑爆），收集后一次批量写入。
        // 板块热度按日取历史快照（loadSectorHeat(asOf)）— 修复"最新快照写全部历史日期"的前视。
        var rows = new ArrayList<MarketContextRow>();
        int count = 0;
        for (LocalDate d : tradingDays) {
            try {
                rows.add(compute(d, loadSectorHeat(d)));
                count++;
            } catch (Exception e) {
                LOG.warn("Failed to compute market context for {}: {}", d, e.getMessage());
            }
        }
        // 单写方：market_context 只落 market 快照库（与 daily_chunk 同生命周期，可整体重建）。
        // 主库不再建表/写入（2026-08 方案 A）；未注册 market 库（测试/旧装配）时跳过并告警。
        if (marketStore != null) marketStore.upsertMarketContextBatch(rows);
        else LOG.warn("market 库未注册，跳过 market_context 写入（{} 天）", rows.size());
        LOG.info("Market context done: {} trading days", count);
    }

    MarketContextRow compute(LocalDate date,
                                                   Map<String, Double> sectorHeat) {
        var bars = klineStore.queryIndex("000905", Market.CN, KlinePeriod.DAILY,
            date.minusDays(400), date);

        double timingScore = TimingScoreUtil.score(bars);

        double drawdown = 0;
        if (bars != null && !bars.isEmpty()) {
            int n = bars.size();
            double today = bars.get(n - 1).close().doubleValue();
            double max60 = today;
            for (int i = Math.max(0, n - 60); i < n; i++) {
                double v = bars.get(i).close().doubleValue();
                if (v > max60) max60 = v;
            }
            drawdown = max60 > 0 ? (max60 - today) / max60 : 0;
        }

        int regime = 1;
        if (bars != null && bars.size() >= 200) {
            var r = TimingScoreUtil.regime(bars);
            regime = switch (r) {
                case BULL -> 2;
                case BEAR -> 0;
                default  -> 1;
            };
        }

        double benchChange = 0;
        if (bars != null && bars.size() >= 2) {
            int n = bars.size();
            double p1 = bars.get(n - 2).close().doubleValue();
            double p2 = bars.get(n - 1).close().doubleValue();
            benchChange = p1 > 0 ? (p2 - p1) / p1 : 0;
        }

        return new MarketContextRow(date, timingScore, drawdown, regime, benchChange, sectorHeat);
    }

    /** 加载指定日期的板块热度（asOf 历史快照；无历史时 getHeatMapAsOf 回退最新）。 */
    Map<String, Double> loadSectorHeat(LocalDate asOf) {
        try {
            var heatMap = sectorHeatService.getHeatMapAsOf(asOf);
            @SuppressWarnings("unchecked")
            var sectors = (List<Map<String, Object>>) heatMap.get("sectors");
            if (sectors != null) {
                var result = new HashMap<String, Double>();
                for (var s : sectors) {
                    result.put((String) s.get("name"),
                        ((Number) s.getOrDefault("changePct", 0.0)).doubleValue());
                }
                return result;
            }
        } catch (Exception e) {
            LOG.debug("loadSectorHeat failed for {}: {}", asOf, e.getMessage());
        }
        return Map.of();
    }
}
