package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.Collection;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * 复权基准失效检测器（2026-08 新增）。
 *
 * <p><b>问题</b>：前复权（qfq）K 线以最新价为基准，股票分红/送转除权后
 * 全部历史价格重新缩放。若增量采集只补缺失日期、未全量重拉该股，
 * 旧基准历史 + 新除权日真实价会混合出"除权缺口"（相邻交易日跳空超涨跌停上限）。
 *
 * <p><b>检测</b>：前复权正确数据中相邻交易日涨跌幅 ≤ 对应板涨跌停上限
 * （主板 10%、创业板/科创板 20% —— 真实市场物理限制，复权后仍成立）。
 * 出现超过上限的跳空（且非停牌复牌/上市初期）→ 该股复权基准已失效，需全量重采。
 *
 * <p>集成：{@code DataCollector#collectDrifted()} 检测失效集合并重采，
 * 避免每次分红后盲目全市场重拉（方案 C 的"时效检测"半）。
 */
public final class AdjustmentDriftDetector {

    private static final Logger LOG = LoggerFactory.getLogger(AdjustmentDriftDetector.class);
    private static final int LOOKBACK_DAYS = 40;          // 检测窗口（覆盖近月除权）
    private static final int MAX_GAP_DAYS = 5;            // 相邻 bar 间隔 >5 天视为停牌复牌，跳过
    private static final double LIMIT_MAIN = 0.10;        // 主板涨跌停
    private static final double LIMIT_STAR = 0.20;        // 创业板/科创板
    private static final double LIMIT_MARGIN = 0.01;      // 余量：涨停价四舍五入到分约 +0.1%，取 1% 避免真实涨停误报
    private static final int MIN_BARS = 10;               // 少于 10 根不判（数据不充分）
    private static final int MIN_TRADING_DAYS = 60;       // 上市不足 60 交易日（次新股无涨跌停限制）不判
    private static final int PARALLELISM = 32;

    private final KlineReadPort klineStore;

    /** 兼容旧测试/调用方的具体类型构造；生产只依赖端口。 */
    public AdjustmentDriftDetector(KlineStore klineStore) {
        this((KlineReadPort) klineStore);
    }

    public AdjustmentDriftDetector(KlineReadPort klineStore) {
        this.klineStore = klineStore;
    }

    /** 单股检测：近 LOOKBACK_DAYS 内是否存在复权失效跳空。 */
    public boolean hasDrift(String code) {
        // 次新股（上市不足 60 交易日）上市初期无涨跌停限制，跳空正常，跳过
        if (klineStore.recordCount(code, Market.CN, KlinePeriod.DAILY) < MIN_TRADING_DAYS) return false;
        LocalDate to = MarketTime.today();
        var bars = klineStore.query(code, Market.CN, KlinePeriod.DAILY,
            to.minusDays(LOOKBACK_DAYS), to);
        return hasDrift(code, bars);
    }

    /** 全市场批量检测（并发，32 路），返回复权失效的股票集合。 */
    public Set<String> detectStale(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return Set.of();
        var stale = ConcurrentHashMap.<String>newKeySet();
        var counter = new AtomicInteger();
        try (var executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("adj-drift-", 0).factory())) {
            var sem = new Semaphore(PARALLELISM);
            var futures = new java.util.ArrayList<java.util.concurrent.Future<?>>(codes.size());
            for (String code : codes) {
                futures.add(executor.submit(() -> {
                    try {
                        sem.acquire();
                        try {
                            if (hasDrift(code)) stale.add(code);
                        } finally {
                            sem.release();
                        }
                        int done = counter.incrementAndGet();
                        if (done % 500 == 0)
                            LOG.info("[adj-drift] 检测 {}/{}", done, codes.size());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            for (var f : futures) {
                try { f.get(); } catch (Exception ignored) {}
            }
        }
        LOG.info("[adj-drift] 复权失效股票 {} 只", stale.size());
        return Collections.unmodifiableSet(stale);
    }

    /** 核心判定：相邻有效交易日涨跌幅超板上限 → 失效。 */
    boolean hasDrift(String code, java.util.List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < MIN_BARS) return false;
        // 只看最近 LOOKBACK 窗口尾部（跳过老数据，避免上市初期无涨跌停干扰）
        int from = Math.max(0, bars.size() - 30);
        double limit = limitPct(code) + LIMIT_MARGIN;
        for (int i = from + 1; i < bars.size(); i++) {
            var prev = bars.get(i - 1);
            var cur = bars.get(i);
            if (prev.close().signum() <= 0 || cur.close().signum() <= 0) continue;
            long gapDays = java.time.temporal.ChronoUnit.DAYS.between(prev.date(), cur.date());
            if (gapDays > MAX_GAP_DAYS) continue;   // 停牌复牌跳空，容忍
            double chg = Math.abs(cur.close().doubleValue() / prev.close().doubleValue() - 1);
            if (chg > limit) return true;
        }
        return false;
    }

    /** 板上限：科创板 688/创业板 300/301 → 20%，其余（主板）→ 10%。 */
    public static double limitPct(String code) {
        if (code == null) return LIMIT_MAIN;
        return (code.startsWith("688") || code.startsWith("300") || code.startsWith("301"))
            ? LIMIT_STAR : LIMIT_MAIN;
    }

    /** 板块涨跌停描述（日志用）。 */
    public static String boardOf(String code) {
        return limitPct(code) >= 0.20 ? "创业/科创20%" : "主板10%";
    }
}
