package com.jujin.agent.market.health;

import com.jujin.agent.storage.db.SectorCache;

import com.jujin.agent.storage.db.FundFlowCache;

import com.jujin.agent.storage.db.NewsCache;

import com.jujin.agent.storage.db.KlineStore;

import com.jujin.agent.storage.db.FinDataStore;


import com.jujin.agent.storage.Market;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * 数据就绪检查器 — 扫描全量 A 股，评估每只股票各因子的数据准备就绪状态。
 *
 * <p>输出聚合报告，说明各数据类型的覆盖率以及哪些股票存在缺口，
 * 为 {@code DataBackfillService} 提供回填依据。
 *
 * <p>不修改任何数据，纯只读审计。
 */
public final class DataReadinessChecker {

    private static final Logger LOG = LoggerFactory.getLogger(DataReadinessChecker.class);

    /** 因子计算需要至少 250 根日 K（ROADMAP/HORIZON_DIST 等最大窗口因子，与 FactorEngine.MAX_REQUIRED_BARS 对齐）。 */
    public static final int MIN_BARS_MOMENTUM = 250;
    /** 因子计算需要至少 20 根日 K（VOLUME / VOL_PRICE_DIR）。 */
    public static final int MIN_BARS_VOLUME = 20;
    /** 因子引擎向后查询 K 线的天数。 */
    public static final int KLINE_LOOKBACK_DAYS = 400;
    /** 基本面出版延迟（天）。 */
    public static final int FUND_PUBLISH_LAG = 90;
    /** 基本面需要至少 2 个年度数据才能做 YoY 增长。 */
    public static final int MIN_FUND_YEARS = 2;
    /** 新闻新鲜度阈值。 */
    public static final int NEWS_FRESH_DAYS = 7;
    /** K 线新鲜度阈值。 */
    public static final int KLINE_FRESH_DAYS = 3;

    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final NewsCache newsCache;
    private final FundFlowCache fundFlowCache;
    private final SectorCache sectorCache;
    private final Path dataDir;   // 公开数据根（注入的是 dataDir，别叫 home）

    @Inject
    public DataReadinessChecker(@Inject("dataDir") Path dataDir,
                                StockInfoIndex stockInfoIndex,
                                KlineStore klineStore,
                                FinDataStore finDataStore,
                                NewsCache newsCache,
                                FundFlowCache fundFlowCache,
                                SectorCache sectorCache) {
        this.dataDir = dataDir;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.newsCache = newsCache;
        this.fundFlowCache = fundFlowCache;
        this.sectorCache = sectorCache;
    }

    /**
     * 全量审计：扫描所有 CN 股票，返回就绪报告。
     */
    public ReadinessReport check() {
        stockInfoIndex.ensureLoaded();
        var allCodes = stockInfoIndex.allCnCodes();
        LOG.info("Readiness check starting for {} CN stocks", allCodes.size());

        var summary = new SummaryBuilder(allCodes.size());
        var gaps = new GapListBuilder();

        LocalDate today = LocalDate.now();
        // 概念标签是全局文件：存在即视为全市场覆盖（与旧口径一致），但只判断一次，
        // 不再为 5300 多只股票重复 stat 同一个文件。
        boolean sectorReady = Files.exists(dataDir.resolve(StoragePaths.MARKET_STOCK_INFO));
        if (sectorReady) {
            summary.sectorHeatReady = allCodes.size();
        }

        for (String code : allCodes) {
            // ── K 线深度检查 ──
            var dailyBars = klineStore.query(code, Market.CN, KlinePeriod.DAILY,
                today.minusDays(KLINE_LOOKBACK_DAYS), today);
            if (dailyBars != null && !dailyBars.isEmpty()) {
                summary.klineHasData++;
                int n = dailyBars.size();
                if (n >= MIN_BARS_MOMENTUM) {
                    summary.klineEnough120++;
                } else if (n >= MIN_BARS_VOLUME) {
                    summary.klineEnough20++;
                }

                // 新鲜度
                LocalDate lastKlineDate = dailyBars.get(dailyBars.size() - 1).date();
                if (lastKlineDate != null) {
                    long staleDays = today.toEpochDay() - lastKlineDate.toEpochDay();
                    if (staleDays <= KLINE_FRESH_DAYS) {
                        summary.klineFresh++;
                    }
                    if (n < MIN_BARS_MOMENTUM) {
                        gaps.insufficientBars.add(code);
                    }
                }
            } else {
                gaps.noKline.add(code);
            }

            // ── 基本面检查 ──
            var fundLines = finDataStore.queryHistory(code, today, FUND_PUBLISH_LAG, 16);
            if (!fundLines.isEmpty()) {
                summary.fundHasData++;

                // 检查是否有 ≥2 年的数据覆盖（用于 YoY）
                var years = new HashSet<String>();
                for (String line : fundLines) {
                    try {
                        var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                        String ds = obj.getString("reportDate");
                        if (ds != null && ds.length() >= 4) {
                            years.add(ds.substring(0, 4));
                        }
                    } catch (Exception ignored) {}
                }
                if (years.size() >= MIN_FUND_YEARS) {
                    summary.fundEnoughYoy++;
                }

                // 检查是否有至少 3 期数据（用于 STABILITY）
                if (fundLines.size() >= 3) {
                    summary.fundEnoughStability++;
                }
            } else {
                gaps.noFundamentals.add(code);
            }

            // ── 新闻检查 ──
            var latestNews = newsCache.latestDate(code);
            if (latestNews.isPresent()) {
                summary.newsHasData++;
                long staleDays = today.toEpochDay() - latestNews.get().toEpochDay();
                if (staleDays <= NEWS_FRESH_DAYS) {
                    summary.newsFresh++;
                }
            } else {
                gaps.noNews.add(code);
            }

            // ── 资金流检查 ──
            // 新鲜度必须看最新一条，不能看最早一条：最早日期新只说明“有近期数据”，
            // 不代表最近还在更新。
            var latestFlow = fundFlowCache.latestDate(code);
            boolean flowFresh = false;
            if (latestFlow.isPresent()) {
                summary.flowHasData++;
                long staleDays = today.toEpochDay() - latestFlow.get().toEpochDay();
                if (staleDays <= NEWS_FRESH_DAYS) {
                    summary.flowFresh++;
                    flowFresh = true;
                }
            } else {
                gaps.noFundFlow.add(code);
            }

            // 全五类新鲜度：K 线、基本面（近 FUND_PUBLISH_LAG 天内有报告）、新闻、
            // 资金流都新鲜，且概念标签文件可用。旧实现直接写 0，等于把“没算”伪装成
            // “全部不新鲜”，这里改为逐只累计真实结果。
            boolean klineFresh = dailyBars != null && !dailyBars.isEmpty()
                && dailyBars.get(dailyBars.size() - 1).date() != null
                && today.toEpochDay() - dailyBars.get(dailyBars.size() - 1).date().toEpochDay()
                    <= KLINE_FRESH_DAYS;
            boolean fundReady = !fundLines.isEmpty();
            boolean newsFresh = latestNews.isPresent()
                && today.toEpochDay() - latestNews.get().toEpochDay() <= NEWS_FRESH_DAYS;
            if (sectorReady && klineFresh && fundReady && newsFresh && flowFresh) {
                summary.allFiveFresh++;
            }
        }

        // 板块快照检查
        summary.sectorSnapshots = new HashMap<>();
        var sectorDir = dataDir.resolve(StoragePaths.MARKET_SECTORS);
        if (Files.exists(sectorDir)) {
            try {
                var files = sectorDir.toFile().listFiles((d, n) -> n.endsWith(".jsonl"));
                if (files != null) {
                    for (var f : files) {
                        try (var lines = Files.lines(f.toPath())) {
                            long count = lines.count();
                            summary.sectorSnapshots.put(f.getName(), (int) count);
                        }
                    }
                }
            } catch (Exception e) {
                LOG.warn("Failed to read sector dir: {}", e.getMessage());
            }
        }

        // 缺口集合可能重叠（同一只股票既缺新闻又缺资金流），必须求并集后
        // 一次性扣除；逐项相减会把重叠缺口重复扣掉，甚至产生负数。
        summary.allFiveReady = sectorReady
            ? allFiveReadyCount(allCodes, gaps.noKline, gaps.noFundamentals,
                gaps.noNews, gaps.noFundFlow)
            : 0;

        LOG.info("Readiness check done: {} stocks, fund={}, flow={}, news={}, kline≥120={}",
            allCodes.size(), summary.fundHasData, summary.flowHasData,
            summary.newsHasData, summary.klineEnough120);

        return new ReadinessReport(summary.build(), gaps.build(), today);
    }

    /**
     * 全五类可用数量：总数减去所有缺口股票的并集。
     *
     * <p>包内可见是为了用纯函数测试重叠缺口；旧实现用四项缺口数量直接相减，
     * 同一只股票可能被扣多次，真实数据上会得到负数。
     */
    static int allFiveReadyCount(java.util.Collection<String> allCodes,
                                 java.util.Collection<String> noKline,
                                 java.util.Collection<String> noFundamentals,
                                 java.util.Collection<String> noNews,
                                 java.util.Collection<String> noFundFlow) {
        var missing = new HashSet<String>();
        missing.addAll(noKline);
        missing.addAll(noFundamentals);
        missing.addAll(noNews);
        missing.addAll(noFundFlow);
        // 防御：缺口列表理论上都在 allCodes 内，但外部数据/测试可能传宽集合。
        missing.retainAll(new HashSet<>(allCodes));
        return Math.max(0, allCodes.size() - missing.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 就绪报告 — 序列化为 JSON。 */
    public record ReadinessReport(
        Summary summary,
        GapList gaps,
        LocalDate checkDate
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("checkDate", checkDate.toString());
            m.put("summary", summary.toJson());
            m.put("gaps", gaps.toJson());
            return m;
        }
    }

    /** 聚合统计。 */
    public record Summary(
        int totalStocks,
        int klineHasData,
        int klineEnough120,
        int klineEnough20,
        int klineFresh,
        int fundHasData,
        int fundEnoughYoy,
        int fundEnoughStability,
        int newsHasData,
        int newsFresh,
        int flowHasData,
        int flowFresh,
        int sectorHeatReady,
        int allFiveReady,
        int allFiveFresh,
        Map<String, Integer> sectorSnapshots
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("totalStocks", totalStocks);
            m.put("klineHasData", klineHasData);
            m.put("klineEnough120", klineEnough120);
            m.put("klineEnough20", klineEnough20);
            m.put("klineFresh", klineFresh);
            m.put("fundHasData", fundHasData);
            m.put("fundEnoughYoy", fundEnoughYoy);
            m.put("fundEnoughStability", fundEnoughStability);
            m.put("newsHasData", newsHasData);
            m.put("newsFresh", newsFresh);
            m.put("flowHasData", flowHasData);
            m.put("flowFresh", flowFresh);
            m.put("sectorHeatReady", sectorHeatReady);
            m.put("allFiveReady", allFiveReady);
            m.put("allFiveFresh", allFiveFresh);
            m.put("sectorSnapshots", sectorSnapshots);
            // 补充百分比
            if (totalStocks > 0) {
                m.put("coverage", Map.of(
                    "kline", Math.round(1000.0 * klineHasData / totalStocks) / 10.0,
                    "klineEnough120", Math.round(1000.0 * klineEnough120 / totalStocks) / 10.0,
                    "fundamentals", Math.round(1000.0 * fundHasData / totalStocks) / 10.0,
                    "news", Math.round(1000.0 * newsHasData / totalStocks) / 10.0,
                    "fundFlow", Math.round(1000.0 * flowHasData / totalStocks) / 10.0
                ));
            }
            return m;
        }
    }

    private static class SummaryBuilder {
        int totalStocks;
        int klineHasData, klineEnough120, klineEnough20, klineFresh;
        int fundHasData, fundEnoughYoy, fundEnoughStability;
        int newsHasData, newsFresh;
        int flowHasData, flowFresh;
        int sectorHeatReady;
        int allFiveReady, allFiveFresh;
        Map<String, Integer> sectorSnapshots = new HashMap<>();

        SummaryBuilder(int total) { this.totalStocks = total; }

        Summary build() {
            return new Summary(totalStocks, klineHasData, klineEnough120, klineEnough20,
                klineFresh, fundHasData, fundEnoughYoy, fundEnoughStability,
                newsHasData, newsFresh, flowHasData, flowFresh,
                sectorHeatReady, allFiveReady, allFiveFresh, sectorSnapshots);
        }
    }

    /** 缺口列表 — 只记录有问题的股票，非缺口期留空。 */
    public record GapList(
        List<String> noKline,
        List<String> insufficientBars,
        List<String> noFundamentals,
        List<String> noNews,
        List<String> noFundFlow
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            if (!noKline.isEmpty()) m.put("noKline", limitList(noKline));
            if (!insufficientBars.isEmpty()) m.put("insufficientBars", limitList(insufficientBars));
            if (!noFundamentals.isEmpty()) m.put("noFundamentals", limitList(noFundamentals));
            if (!noNews.isEmpty()) m.put("noNews", limitList(noNews));
            if (!noFundFlow.isEmpty()) m.put("noFundFlow", limitList(noFundFlow));
            m.put("gapCounts", Map.of(
                "noKline", noKline.size(),
                "insufficientBars", insufficientBars.size(),
                "noFundamentals", noFundamentals.size(),
                "noNews", noNews.size(),
                "noFundFlow", noFundFlow.size()
            ));
            return m;
        }

        private static List<String> limitList(List<String> list) {
            if (list.size() <= 20) return list;
            var head = new ArrayList<>(list.subList(0, 20));
            head.add("… (" + (list.size() - 20) + " more)");
            return head;
        }
    }

    private static class GapListBuilder {
        final List<String> noKline = new ArrayList<>();
        final List<String> insufficientBars = new ArrayList<>();
        final List<String> noFundamentals = new ArrayList<>();
        final List<String> noNews = new ArrayList<>();
        final List<String> noFundFlow = new ArrayList<>();

        GapList build() {
            return new GapList(noKline, insufficientBars, noFundamentals, noNews, noFundFlow);
        }
    }
}
