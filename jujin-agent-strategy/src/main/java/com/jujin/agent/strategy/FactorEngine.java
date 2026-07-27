package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.FundamentalsRefreshService;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.data.DabanClient;
import com.jujin.agent.data.HotStocksClient;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.db.LimitUpCache;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 客观因子引擎 — 从本地缓存一次性算出 {@link StockFactors}(各因子 0-100 强度)。
 *
 * <p><strong>预处理 Step 1（策略因子）</strong>：本类所有因子都是原始 K 线 + 基本面的纯数学变换，
 * 不依赖策略权重/截面排名/组合状态。计算结果写入 {@link PrecomputedFactorStore}，
 * 回测不重复计算。如需新增因子，请确保它只依赖已有入参（{@code bars, fundLines}）
 * 或现有 cache（newsCache/fundFlowCache 等），不要引入策略层概念。
 *
 * <p>三种投资哲学共享同一份因子;因子强度保持客观(越高=该因子越显著),
 * "好/坏"由哲学用符号决定。所有输入均来自现有数据层,无新增网络依赖。
 *
 * <p>强度归一化区间基于 A 股实际分布经验值:
 * <pre>
 *   PE:  [5, 40]   → 0-100  (越高越贵)
 *   PB:  [0.5, 5]  → 0-100  (越高越贵)
 *   PS:  [0.3, 5]  → 0-100  (越高越贵, 市销率偏低因营收基数大)
 *   ROE: [0, 40%]  → 0-100  (越高越好, 40%封顶=A股高ROE上限)
 *   毛利率: [0, 60%] → 0-100 (60%封顶=高毛利消费/医药)
 *   净利率: [0, 40%] → 0-100
 *   负债率: [0, 100%]→ 0-100 (越高杠杆越大)
 *   流动比: [0, 3]   → 0-100
 *   EPS增长: [-50%, +50%] → 0-100
 *   营收增长: 同上
 *   动量(半年收益): [-30%, +50%] → 0-100
 *   资金流: 近5日主力方向 → 0-100 (全流入=100, 全流出=0)
 *   股息率: [0, 5%] → 0-100 (越高分红越多)
 * </pre>
 *
 * <p>Freeway 约定: 构造函数 {@code @Inject}, 全部经 IoC 装配, 不手动 new。
 */
public final class FactorEngine {

    private static final Logger LOG = LoggerFactory.getLogger(FactorEngine.class);

    /** 限制并发 H2 查询数（连接池很小，VT 太多会撑爆）。 */
    private static final java.util.concurrent.Semaphore H2_QUOTA = new java.util.concurrent.Semaphore(
        Math.max(2, Runtime.getRuntime().availableProcessors()));

    /** 所有因子计算需要的最大 K 线根数。新增指标需更多数据时更新此值即可。 */
    private static final int MAX_REQUIRED_BARS = 250;  // roadmapStage 需要最多

    /** 从 MAX_REQUIRED_BARS 推导的日历日回看窗口。250 交易日 ≈ 365 日历日。 */
    private static final int LOOKBACK_CALENDAR_DAYS = MAX_REQUIRED_BARS * 2;  // 500天，含周末假日余量

    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final FundFlowCache fundFlowCache;
    private final NewsCache newsCache;
    private final SectorHeatService sectorHeatService;
    private final SectorRSService sectorRSService;
    private final FundamentalsRefreshService fundamentalsRefreshService;
    private final DabanClient dabanClient;
    private final HotStocksClient hotStocksClient;
    private final LimitUpCache limitUpCache;

    @Inject
    public FactorEngine(KlineStore klineStore,
                        FinDataStore finDataStore,
                        FundFlowCache fundFlowCache,
                        NewsCache newsCache,
                        SectorHeatService sectorHeatService,
                        SectorRSService sectorRSService,
                        FundamentalsRefreshService fundamentalsRefreshService,
                        DabanClient dabanClient,
                        HotStocksClient hotStocksClient,
                        LimitUpCache limitUpCache) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.fundFlowCache = fundFlowCache;
        this.newsCache = newsCache;
        this.sectorHeatService = sectorHeatService;
        this.sectorRSService = sectorRSService;
        this.fundamentalsRefreshService = fundamentalsRefreshService;
        this.dabanClient = dabanClient;
        this.hotStocksClient = hotStocksClient;
        this.limitUpCache = limitUpCache;
    }

    /** 设为 true 时所有因子仅用本地缓存数据，不发起网络请求（预计算/回测用）。 */
    private volatile boolean cacheOnly = false;
    public void setCacheOnly(boolean v) { this.cacheOnly = v; }

    /** 算某股票在 asOf 时点的全部客观因子强度。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf) {
        var bars = klineStore.query(stock.code(), Market.CN, KlineStore.Period.DAILY,
            asOf.minusDays(LOOKBACK_CALENDAR_DAYS), asOf);
        var fundLines = finDataStore.queryHistory(stock.code(), asOf, 90, 16);
        fundamentalsRefreshService.ensureFresh(stock.code());
        return computeWithData(stock, asOf, bars, fundLines);
    }

    /**
     * 批量计算 — 加载一次数据，计算多天的因子（预计算用）。
     *
     * <p>和 {@link #compute} 的区别在于 IO 模式：
     * {@code compute} 每天调一次，每次查 K 线和基本面；
     * 而 {@code computeBatch} 一次 IO 加载全量 K 线 + 基本面，
     * 在内存中逐日切片计算。适合预计算场景（5534 只股票 × 500 交易日）。
     *
     * <p>流程：
     * <ol>
     *   <li>一次性加载整段 K 线（回看 400 天保证动量足够数据）</li>
     *   <li>一次性加载基本面（用最后日期查，含全部已发布季报）</li>
     *   <li>按 reportDate 排序基本面备用</li>
     *   <li>逐日调用 {@link #computeWithData}（纯内存运算，无 IO）</li>
     * </ol>
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates) {
        return computeBatch(stock, dates, null);
    }

    /**
     * 批量计算 — 支持外部传入预加载的基本面数据。
     *
     * @param stock       股票
     * @param dates       交易日列表
     * @param fundLines  预加载的基本面数据（code → JSON行列表），null 时自动从 H2 加载
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                      List<String> fundLines) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate first = dates.get(0);
        LocalDate last = dates.get(dates.size() - 1);

        // 1. 一次性加载全量 K 线（回看=MAX_REQUIRED_BARS×2 日历日，保证所有指标有足够数据）
        var allBars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
            first.minusDays(LOOKBACK_CALENDAR_DAYS), last);
        if (allBars == null || allBars.isEmpty()) return Map.of();

        return computeBatch(stock, dates, fundLines, allBars);
    }

    /**
     * 批量计算 — 支持外部传入预加载的基本面+K线数据。
     *
     * <p>如果调用方已经加载了 K 线数据（如 {@code FactorPrecomputeService.computeStock}
     * 已为提取股价加载过），传进来避免重复 IO。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                      List<String> fundLines, List<KLineBar> allBars) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate last = dates.get(dates.size() - 1);

        // 检查 K 线是否足够各指标计算，不足时打一次日志
        int maxBars = allBars.size();
        checkInsufficientBars(code, maxBars);

        // 基本面：优先使用外部传入的预加载数据，避免并发查 H2
        List<String> allFundLines = fundLines;
        if (allFundLines == null) {
            try {
                H2_QUOTA.acquire();
                allFundLines = finDataStore.queryHistory(code, last, 90, 32);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Map.of();
            } finally {
                H2_QUOTA.release();
            }
        }

        // 把基本面按 reportDate 排序备用（用于按 asOf 过滤）
        var sortedFundLines = sortFundLinesByDate(allFundLines);

        // 逐日计算（内存操作，无 IO）
        Map<LocalDate, StockFactors> results = new HashMap<>();
        for (LocalDate d : dates) {
            try {
                // 截取到 d 日的 K 线
                List<KLineBar> barsUpToD = filterBarsUpTo(allBars, d);
                if (barsUpToD.isEmpty()) continue;

                // 过滤到 d 日可用的基本面（考虑 90 天发布延迟）
                List<String> fundLinesAsOf = filterFundLinesAsOf(sortedFundLines, d, 90);

                var sf = computeWithData(stock, d, barsUpToD, fundLinesAsOf);
                if (sf.available() >= 3) {
                    results.put(d, sf);
                }
            } catch (Exception e) {
                LOG.debug("computeBatch {}@{}: {}", code, d, e.getMessage());
            }
        }
        return results;
    }

    /**
     * 检查 K 线根数是否足够计算所有策略因子，不足时写日志说明哪些因子缺失。
     * 每只股票在批处理开始时只打一次。
     */
    private static void checkInsufficientBars(String code, int maxBars) {
        if (maxBars >= MAX_REQUIRED_BARS) return;
        var missing = new ArrayList<String>();
        if (maxBars < 250) missing.add("ROADMAP(需250)");
        if (maxBars < 120) missing.add("MOMENTUM/PRICE52W/REVERSAL/ACCEL(需120)");
        if (maxBars < 60)  missing.add("ACCUMULATION(需60)");
        if (maxBars < 20)  missing.add("VOLUME/VOL_PRICE_DIV/LEADERSHIP(需20)");
        if (!missing.isEmpty()) {
            LOG.warn("{}: 仅{}根K线，以下策略因子无法计算: {}", code, maxBars, String.join(", ", missing));
        }
    }

    /**
     * 纯因子计算（数据已加载好，只做数学运算）。
     * 与 {@link #compute} 的计算逻辑完全一致，区别是不再查 IO。
     *
     * <p>只计算策略因子（动量/估值/质量/成长/情绪/资金流等）。
     * 技术指标（MACD/RSI/KDJ/Bollinger）由 {@link TechPrecomputeService} 独立计算。
     */
    private StockFactors computeWithData(StockIdentity stock, LocalDate asOf,
                                          List<KLineBar> bars, List<String> fundLines) {
        Map<Factor, Double> f = new EnumMap<>(Factor.class);
        String code = stock.code();

        if (bars != null && !bars.isEmpty()) {
            double price = bars.get(bars.size() - 1).close().doubleValue();
            if (price > 0) {
                if (bars.size() >= 120) {
                    f.put(Factor.MOMENTUM, momentumIntensity(bars));
                    f.put(Factor.PRICE52W, price52wIntensity(bars));
                }
                if (bars.size() >= 20) {
                    f.put(Factor.VOLUME, volumeIntensity(bars));
                }
                if (bars.size() >= 20) {
                    f.put(Factor.VOL_PRICE_DIV, volPriceDivergence(bars));
                }
                if (bars.size() >= 120) {
                    double mom = momentumRaw(bars);
                    f.put(Factor.REVERSAL, reversalIntensity(mom));
                }
                if (bars.size() >= 60) {
                    f.put(Factor.ACCUMULATION, accumulationIntensity(bars));
                }
                if (bars.size() >= 250) {
                    f.put(Factor.ROADMAP, roadmapStage(bars));
                }
                boolean latestLossMaking = latestHasLoss(fundLines);
                Double ttmEps = ValuationScoreUtil.ttmEpsFromCacheLines(fundLines);
                if (!latestLossMaking && ttmEps != null && ttmEps > 0) {
                    f.put(Factor.PE, peIntensity(price / ttmEps));
                }
                computeFundamentals(fundLines, price, f);
            }
        }

        // 情绪
        try {
            double sent = ScoreUtils.scoreSentiment(newsCache.query(code, asOf));
            f.put(Factor.SENTIMENT, sent);
        } catch (Exception ignored) {}

        // 资金流
        computeFlow(code, asOf, f);

        // 板块热度（内存操作，极快）
        try {
            double heat = sectorHeatService.getStockSectorHeat(code);
            if (heat > 0) f.put(Factor.SECTOR_HEAT, heat * 100);
        } catch (Exception ignored) {}

        // 板块 RS 加速度
        try {
            double rsAccel = sectorRSService.getStockRSAccel(code, asOf);
            if (rsAccel != Factor.NEUTRAL) f.put(Factor.SECTOR_RS_ACCEL, rsAccel);
        } catch (Exception ignored) {}

        // 交互因子
        if (f.containsKey(Factor.CASH_QUALITY) && f.containsKey(Factor.ROE)) {
            f.put(Factor.TRUE_PROFIT, Math.min(f.get(Factor.CASH_QUALITY), f.get(Factor.ROE)));
        }
        if (f.containsKey(Factor.MOMENTUM) && f.containsKey(Factor.VOLUME)) {
            double confirmed = f.get(Factor.MOMENTUM) * (1 + (f.get(Factor.VOLUME) - 50) / 100);
            f.put(Factor.MOMENTUM_CONFIRMED, clamp(confirmed));
        }
        if (bars != null && bars.size() >= 120) {
            double m20 = momentumRaw20(bars);
            double m60 = momentumRaw60(bars);
            f.put(Factor.MOMENTUM_ACCEL, clamp((m20 - m60 + 0.2) / 0.4 * 100));
        }
        if (bars != null && bars.size() >= 20) {
            double stockChg = momentumRaw20(bars);
            double sectorChg = 0;
            try { sectorChg = sectorHeatService.getStockSectorHeat(code); } catch (Exception ignored) {}
            double leadership = stockChg - sectorChg;
            f.put(Factor.MOMENTUM_LEADERSHIP, clamp((leadership + 0.15) / 0.30 * 100));
        }

        // ── 打板/短线情绪因子（全市场信号，实时领先指标）──
        computeLimitUpFactors(code, asOf, f);

        // 🆕 MOMENTUM_MOOD_ADJUSTED: 打板情绪缩放动量（仅极端时介入）
        if (f.containsKey(Factor.MOMENTUM) && f.containsKey(Factor.BREAK_RATE_FEAR)
            && f.containsKey(Factor.BOARD_HEIGHT)) {
            double momentum = f.get(Factor.MOMENTUM);
            double fear = f.get(Factor.BREAK_RATE_FEAR);
            double height = f.get(Factor.BOARD_HEIGHT);

            // 将 fear(0-100) 和 height(0-100) 还原为原始炸板率和连板高度
            double breakRate = (100 - fear) / 2.0;  // fear = 100 - breakRate*2
            int maxHeight = (int) Math.round(height / 10.0);

            // P2: 移动平均 — 从缓存取近3日均值平滑单日噪声
            double avgBreakRate = breakRate;
            int avgMaxHeight = maxHeight;
            try {
                var recent = limitUpCache.queryRecent(3, asOf);
                if (recent.size() >= 2) { // 至少有缓存数据
                    double sumBr = breakRate;
                    double sumMh = maxHeight;
                    int n = 1;
                    for (var s : recent) {
                        if (!s.date().equals(asOf)) {
                            sumBr += s.breakRate();
                            sumMh += s.maxHeight();
                            n++;
                        }
                    }
                    avgBreakRate = sumBr / n;
                    avgMaxHeight = (int) Math.round(sumMh / n);
                }
            } catch (Exception e) {
                LOG.debug("LimitUpCache MA query failed: {}", e.getMessage());
            }

            // P2: 阈值触发 — 只在极端/显著时介入，平时中性
            double moodMultiplier;
            if (avgBreakRate < 10 && avgMaxHeight >= 5) {
                moodMultiplier = 1.15;  // 主升：低炸板+高连板 → 动量信号可信，放大
            } else if (avgBreakRate > 35 || avgMaxHeight < 2) {
                moodMultiplier = 0.80;  // 退潮/冰点：高炸板或低连板 → 压缩动量
            } else if (avgBreakRate < 20 && avgMaxHeight >= 3) {
                moodMultiplier = 1.05;  // 活跃：轻微放大
            } else if (avgBreakRate > 25) {
                moodMultiplier = 0.95;  // 偏弱：轻微压缩
            } else {
                moodMultiplier = 1.0;   // 中性：不介入
            }

            // 缩放后的动量 = 偏离中性 × 系数 + 中性
            double adjusted = clamp((momentum - Factor.NEUTRAL) * moodMultiplier + Factor.NEUTRAL);
            f.put(Factor.MOMENTUM_MOOD_ADJUSTED, adjusted);

            LOG.debug("MOMENTUM_MOOD: momentum={}, breakRate={}→avg={}, height={}→avg={}, multiplier={}, adjusted={}",
                momentum, breakRate, avgBreakRate, maxHeight, avgMaxHeight, moodMultiplier, adjusted);
        }

        return StockFactors.of(f);
    }

    /**
     * 截取 K 线到某个日期（含）。
     *
     * <p>{@link #computeBatch} 一次性加载了跨 400+ 天的全量 K 线数组，
     * 计算某一天时需要截取当天的前视数据，避免引入未来信息。
     * 二分查找 O(log n)，比逐日重建列表代价低。
     */
    private static List<KLineBar> filterBarsUpTo(List<KLineBar> all, LocalDate upTo) {
        int idx = -1;
        for (int i = 0; i < all.size(); i++) {
            if (!all.get(i).date().isAfter(upTo)) idx = i;
            else break;
        }
        return idx >= 0 ? all.subList(0, idx + 1) : List.of();
    }

    /**
     * 按 reportDate 排序基本面数据（最新在前）。
     *
     * <p>将 JSON 行解析为 (reportDate, rawLine) pair 并排序，
     * 供 {@link #filterFundLinesAsOf} 快速按日期截取。
     * 排序结果在 {@link #computeBatch} 中缓存复用于所有交易日。
     */
    private static List<Map.Entry<LocalDate, String>> sortFundLinesByDate(List<String> lines) {
        var list = new ArrayList<Map.Entry<LocalDate, String>>();
        for (String line : lines) {
            try {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                list.add(Map.entry(LocalDate.parse(ds.substring(0, 10)), line));
            } catch (Exception ignored) {}
        }
        list.sort(Map.Entry.comparingByKey());
        return list;
    }

    /**
     * 过滤基本面数据：仅保留在 asOf 前已发布（考虑 publishLag）的季报。
     *
     * <p>A 股财报有 90 天发布延迟（年报 4 月底前，季报 1 个月），
     * 直接在 asOf 日期使用最新报表会引入前视偏差。
     * 此方法通过 {@code reportDate + publishLagDays <= asOf} 过滤，
     * 确保只使用在该日期前已实际发布的财务数据。
     */
    private static List<String> filterFundLinesAsOf(
            List<Map.Entry<LocalDate, String>> sorted, LocalDate asOf, int publishLagDays) {
        var result = new ArrayList<String>();
        for (var e : sorted) {
            // reportDate + publishLag <= asOf 才算已发布
            if (!e.getKey().plusDays(publishLagDays).isAfter(asOf)) {
                result.add(e.getValue());
            }
        }
        return result;
    }

    // ═══════════════════════════════════════════════════
    // 基本面: PB/ROE/毛利/净利/负债/流动 + PS + 股息 + 成长 + 稳定性
    // ═══════════════════════════════════════════════════

    private void computeFundamentals(List<String> lines, double price,
                                      Map<Factor, Double> f) {
        if (lines.isEmpty()) return;

        var sorted = dedupAndSort(lines);
        if (sorted.isEmpty()) return;

        // 最新一期基本面快照
        Fund latest = parseFund(sorted.get(sorted.size() - 1).getValue());
        // 负净资产闸门: 资不抵债则所有盈利/估值因子归零
        boolean insolvent = latest != null
            && latest.totalEquity != null && latest.totalEquity <= 0;
        if (latest != null) {

            if (latest.bps != null && latest.bps > 0) {
                f.put(Factor.PB, insolvent ? 0 : pbIntensity(price / latest.bps));
            }
            f.put(Factor.ROE, insolvent ? 0 : (latest.roe != null ? pctIntensity(latest.roe, 40) : null));
            if (latest.grossMargin != null) f.put(Factor.GROSS_MARGIN, insolvent ? 0 : pctIntensity(latest.grossMargin, 60));
            if (latest.netMargin != null) f.put(Factor.NET_MARGIN, insolvent ? 0 : pctIntensity(latest.netMargin, 40));
            if (latest.debtRatio != null) f.put(Factor.DEBT, insolvent ? 0 : pctIntensity(latest.debtRatio, 100));
            if (latest.currentRatio != null) f.put(Factor.CURRENT_RATIO, insolvent ? 0 : pctIntensity(latest.currentRatio, 3));

            // PS 市销率: shares=netProfit/EPS → PS=price/(revenue/shares)
            if (!insolvent
                    && latest.revenue != null && latest.revenue > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && latest.eps != null && latest.eps > 0) {
                double shares = latest.netProfit / latest.eps;
                double revenuePerShare = latest.revenue / shares;
                if (revenuePerShare > 0) {
                    double ps = price / revenuePerShare;
                    f.put(Factor.PS, psIntensity(ps));
                }
            }

            // 股息率: 年报 EPS × 30% 估算每股股息（A股平均分红率）
            // 仅对企业有持续盈利的股票生效; EPS≤0 的不参与
            if (latest.eps != null && latest.eps > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && price > 0) {
                double estDividend = latest.eps * 0.30;
                double yield = estDividend / price * 100;
                f.put(Factor.DIVIDEND, pctIntensity(yield, 5)); // 5%=满分
            }
        }

        // 成长: 匹配同季 (mm-dd) 做 YoY
        if (insolvent) zeroOut(f, Factor.EPS_GROWTH, Factor.REV_GROWTH, Factor.STABILITY,
            Factor.REVENUE_SCALE, Factor.ASSET_SCALE,
            Factor.TRUE_PROFIT, Factor.ROA, Factor.CASH_QUALITY,
            Factor.ACCUMULATION, Factor.ROADMAP);
        else {
            computeGrowth(sorted, f);
            computeStability(sorted, f);

            // 规模因子 + 深度质量因子（12字段补全后新增）
            if (latest != null) {
                if (latest.revenue != null && latest.revenue > 0) {
                    f.put(Factor.REVENUE_SCALE, scaleIntensity(latest.revenue));
                }
                if (latest.bps != null && latest.bps > 0 && latest.eps != null && latest.eps > 0
                        && latest.netProfit != null && latest.netProfit > 0) {
                    double shares = latest.netProfit / latest.eps;
                    double derivedEquity = shares * latest.bps;
                    f.put(Factor.ASSET_SCALE, scaleIntensity(derivedEquity));
                }
                // 深度质量: 从 JSON 提取 balance sheet + cash flow 字段
                String latestJson = sorted.get(sorted.size() - 1).getValue();
                computeDeepQuality(latestJson, latest.revenue, latest.netProfit, latest.eps, f);
            }
        }
    }

    private static void zeroOut(Map<Factor, Double> f, Factor... factors) {
        for (var x : factors) f.put(x, 0.0);
    }

    /** 现金质量 / 资产周转率 / 权益乘数 / ROA（依赖 balance sheet + cash flow）。 */
    private void computeDeepQuality(String json, Double revenue, Double netProfit,
                                     Double eps, Map<Factor, Double> f) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            // 总资产 / 归母权益（优先 API 直接值，无则用 bps 推导）
            Double ta = dbl(o, "totalAssets");
            Double te = dbl(o, "totalEquity");
            // 每股经营现金流
            Double ocfs = dbl(o, "opCashFlowPerShare");

            // ROA = netProfit / totalAssets
            if (ta != null && ta > 0 && netProfit != null && netProfit > 0) {
                double roa = netProfit / ta * 100; // %
                f.put(Factor.ROA, pctIntensity(roa, 20));
            }
            // Asset turnover = revenue / totalAssets
            if (ta != null && ta > 0 && revenue != null && revenue > 0) {
                double turnover = revenue / ta;
                f.put(Factor.ASSET_TURNOVER, clamp(turnover / 3.0 * 100));
            }
            // Equity multiplier = totalAssets / totalEquity  (higher = more leverage)
            if (ta != null && ta > 0 && te != null && te > 0) {
                double em = ta / te;
                f.put(Factor.EQUITY_MULTIPLIER, clamp((em - 1) / 9.0 * 100));
            }
            // Cash quality = opCashFlowPerShare / eps
            if (ocfs != null && eps != null && eps > 0) {
                double cq = ocfs / eps;
                f.put(Factor.CASH_QUALITY, clamp(cq * 100));
            }
            // 行业盈利增速: 个股 netProfitYoy 作代理 (后续升级按概念标签聚合)
            Double npy = dbl(o, "netProfitYoy");
            if (npy != null) f.put(Factor.SECTOR_EARNINGS, pctIntensity(Math.max(npy, 0), 50));
        } catch (Exception ignored) {}
    }

    /** 匹配个股概念标签与行业涨停分布，0-100归一化。 */
    private double matchIndustryHeat(List<String> tags, Map<String, Integer> industryCount) {
        int maxCount = 0;
        for (String tag : tags) {
            for (var e : industryCount.entrySet()) {
                if (e.getKey().contains(tag) || tag.contains(e.getKey()))
                    maxCount = Math.max(maxCount, e.getValue());
            }
        }
        return clamp(maxCount * 10.0);
    }

    // ═══════════════════════════════════════════════════
    // 打板/短线情绪因子: 实时领先信号
    // ═══════════════════════════════════════════════════

    /**
     * 计算打板因子。
     *
     * <p><b>P1 缓存策略</b>：asOf == today → 实时拉 DabanClient API；
     * asOf < today → 从 LimitUpCache 读历史快照（解决回测不可用问题）。
     */
    void computeLimitUpFactors(String code, LocalDate asOf, Map<Factor, Double> f) {
        // precompute 模式：不调用外部 API，只从本地缓存读取
        if (cacheOnly) return;

        boolean isToday = asOf.equals(LocalDate.now());
        var tags = sectorHeatService.getConceptTags(code);

        // 1. LIMIT_UP_HEAT: 个股概念中涨停家数最多的板块归一化
        try {
            if (isToday) {
                String dateStr = asOf.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
                var zt = dabanClient.fetchZTPool(dateStr);
                if (!zt.isEmpty()) {
                    var industryCount = new java.util.HashMap<String, Integer>();
                    for (var s : zt) {
                        if (!s.industry().isBlank())
                            industryCount.merge(s.industry(), 1, Integer::sum);
                    }
                    double heat = matchIndustryHeat(tags, industryCount);
                    f.put(Factor.LIMIT_UP_HEAT, heat);
                }
            } else {
                var snap = limitUpCache.query(asOf);
                if (snap.isPresent() && !snap.get().industryHeat().isEmpty()) {
                    double heat = matchIndustryHeat(tags, snap.get().industryHeat());
                    f.put(Factor.LIMIT_UP_HEAT, heat);
                }
            }
        } catch (Exception e) {
            LOG.debug("LIMIT_UP_HEAT compute failed for {}: {}", code, e.getMessage());
        }

        // 2. BREAK_RATE_FEAR + 3. BOARD_HEIGHT: 全市场打板情绪
        try {
            if (isToday) {
                String dateStr = asOf.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
                var sent = dabanClient.calcSentiment(dateStr);
                if (sent != null) {
                    double fear = clamp(100 - sent.breakRate() * 2);
                    f.put(Factor.BREAK_RATE_FEAR, fear);
                    double height = clamp(sent.maxHeight() * 10.0);
                    f.put(Factor.BOARD_HEIGHT, height);
                    LOG.debug("打板情绪因子(实时): breakRate={}%, maxHeight={}板 → fear={}, height={}",
                        sent.breakRate(), sent.maxHeight(), fear, height);
                }
            } else {
                var snap = limitUpCache.query(asOf);
                if (snap.isPresent()) {
                    var s = snap.get();
                    double fear = clamp(100 - s.breakRate() * 2);
                    f.put(Factor.BREAK_RATE_FEAR, fear);
                    double height = clamp(s.maxHeight() * 10.0);
                    f.put(Factor.BOARD_HEIGHT, height);
                    LOG.debug("打板情绪因子(缓存): breakRate={}%, maxHeight={}板 → fear={}, height={}",
                        s.breakRate(), s.maxHeight(), fear, height);
                }
            }
        } catch (Exception e) {
            LOG.debug("BREAK_RATE_FEAR/BOARD_HEIGHT compute failed: {}", e.getMessage());
        }

        // 4. THEME_ALIGNMENT: 个股概念与主线涨停题材匹配度
        try {
            List<String> topReasons;
            if (isToday) {
                String dateStr = asOf.format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
                var ths = dabanClient.fetchThsLimitUp(dateStr);
                if (!ths.isEmpty()) {
                    var reasonCount = new java.util.LinkedHashMap<String, Integer>();
                    for (var r : ths) {
                        if (r.reason() != null && !r.reason().isBlank())
                            reasonCount.merge(r.reason(), 1, Integer::sum);
                    }
                    topReasons = reasonCount.entrySet().stream()
                        .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                        .limit(3)
                        .map(java.util.Map.Entry::getKey)
                        .toList();
                } else {
                    topReasons = List.of();
                }
            } else {
                var snap = limitUpCache.query(asOf);
                topReasons = snap.map(LimitUpCache.Snapshot::topThemes).orElse(List.of());
            }
            if (!topReasons.isEmpty()) {
                double alignment = 0;
                int matches = 0;
                for (String tag : tags) {
                    for (String reason : topReasons) {
                        if (reason.contains(tag) || tag.contains(reason)) {
                            matches++;
                            break;
                        }
                    }
                }
                alignment = clamp(matches * 100.0 / Math.min(topReasons.size(), 3));
                f.put(Factor.THEME_ALIGNMENT, alignment);
            }
        } catch (Exception e) {
            LOG.debug("THEME_ALIGNMENT compute failed for {}: {}", code, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════
    // 资金流因子: 解析 FundFlowCache 近5日内容
    // ═══════════════════════════════════════════════════

    void computeFlow(String code, LocalDate asOf, Map<Factor, Double> f) {
        var lines = fundFlowCache.query(code, asOf);
        if (lines.isEmpty()) return;

        int inflow = 0, outflow = 0;
        for (int i = Math.max(0, lines.size() - 5); i < lines.size(); i++) {
            String content = lines.get(i);
            if (content == null) continue;
            if (content.contains("主力流入")) inflow++;
            else if (content.contains("主力流出")) outflow++;
        }

        int total = inflow + outflow;
        if (total == 0) return;

        // 全流入=100, 全流出=0, 中性=50
        double score = 50 + (inflow - outflow) * 50.0 / total;
        f.put(Factor.FLOW, clamp(score));
    }

    // ═══════════════════════════════════════════════════
    // 去重/排序/解析
    // ═══════════════════════════════════════════════════

    private static List<Map.Entry<LocalDate, String>> dedupAndSort(List<String> lines) {
        var map = new LinkedHashMap<LocalDate, String>();
        for (String line : lines) {
            try {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                LocalDate d = LocalDate.parse(ds.substring(0, 10));
                map.put(d, line);
            } catch (Exception ignored) {}
        }
        return map.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .collect(Collectors.toList());
    }

    private void computeGrowth(List<Map.Entry<LocalDate, String>> sorted,
                                Map<Factor, Double> f) {
        if (sorted.size() < 2) return;

        var latest = sorted.get(sorted.size() - 1);
        String mmdd = latest.getKey().toString().substring(5, 10);
        String year = latest.getKey().toString().substring(0, 4);
        Fund latestFund = parseFund(latest.getValue());
        if (latestFund == null) return;

        for (int i = sorted.size() - 2; i >= 0; i--) {
            var cand = sorted.get(i);
            String cMmdd = cand.getKey().toString().substring(5, 10);
            String cYear = cand.getKey().toString().substring(0, 4);
            if (cMmdd.equals(mmdd) && !cYear.equals(year)) {
                Fund yearAgo = parseFund(cand.getValue());
                if (yearAgo == null) break;
                if (latestFund.eps != null && yearAgo.eps != null && yearAgo.eps > 0) {
                    double growth = (latestFund.eps - yearAgo.eps) / yearAgo.eps;
                    f.put(Factor.EPS_GROWTH, pctIntensity(growth * 100, 50));
                }
                if (latestFund.revenue != null && yearAgo.revenue != null && yearAgo.revenue > 0) {
                    double growth = (latestFund.revenue - yearAgo.revenue) / yearAgo.revenue;
                    f.put(Factor.REV_GROWTH, pctIntensity(growth * 100, 50));
                }
                break;
            }
        }
    }

    private void computeStability(List<Map.Entry<LocalDate, String>> sorted,
                                   Map<Factor, Double> f) {
        var roes = new ArrayList<Double>();
        for (var e : sorted) {
            Fund fu = parseFund(e.getValue());
            if (fu != null && fu.roe != null) roes.add(fu.roe);
        }
        if (roes.size() >= 3) {
            double mean = roes.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double var = roes.stream().mapToDouble(r -> (r - mean) * (r - mean)).average().orElse(0);
            double std = Math.sqrt(var);
            f.put(Factor.STABILITY, clamp((20 - std) / 20 * 100));
        }
    }

    // ═══════════════════════════════════════════════════
    // 强度归一化 (0-100, 越高=因子越显著)
    // ═══════════════════════════════════════════════════

    /** PE 强度: [5,40] → 0-100。5 以下极便宜(0),40 以上极贵(100)。 */
    /** 最新一期是否资不抵债: totalEquity≤0 → PE 无意义，跳过。 */
    private static boolean latestHasLoss(List<String> lines) {
        if (lines == null || lines.isEmpty()) return false;
        String last = lines.get(lines.size() - 1);
        Fund f = parseFund(last);
        return f != null && f.totalEquity != null && f.totalEquity <= 0;
    }

    private static double peIntensity(double pe) {
        return clamp((pe - 5) / (40 - 5) * 100);
    }

    /** PB 强度: [0.5,5] → 0-100。0.5 以下破净(0),5 以上极贵(100)。 */
    private static double pbIntensity(double pb) {
        return clamp((pb - 0.5) / (5 - 0.5) * 100);
    }

    /** PS 强度: [0.3,5] → 0-100。0.3 以下极便宜,5 以上极贵。 */
    private static double psIntensity(double ps) {
        return clamp((ps - 0.3) / (5 - 0.3) * 100);
    }

    /**
     * 百分比强度归一化。full 为该指标的经验上限,full 以上=100。
     * <pre>
     *   ROE full=40        A股 ROE 实际分布多在 [0,25], 40 为高ROE上限
     *   毛利率 full=60      毛利率分布宽, 60%+ 属高毛利消费/医药
     *   净利率 full=40      40%+ 属极优质
     *   负债率 full=100     100% 杠杆上限
     *   流动比 full=3       3倍流动比已很安全
     *   增速 full=50        50% YoY增速上限(超出即满分)
     *   股息率 full=5       5%=满分(年化5%已很高)
     * </pre>
     */
    private static double pctIntensity(Double pct, double full) {
        if (pct == null) return Factor.NEUTRAL;
        return clamp(pct / full * 100);
    }

    /** 动量强度: 约半年(120根日K)收益, [-30%,+50%] → 0-100。调用前已确认 bars≥120。 */
    private static double momentumIntensity(List<? extends KLineBar> bars) {
        double ret = momentumRaw(bars);
        return clamp((ret + 0.3) / (0.5 + 0.3) * 100);
    }

    /** 52周价位强度: 0=52周最低,100=52周最高。 */
    private static double price52wIntensity(List<? extends KLineBar> bars) {
        int n = Math.min(bars.size(), 250);
        double last = bars.get(bars.size() - 1).close().doubleValue();
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            double c = bars.get(i).close().doubleValue();
            if (c > 0) { lo = Math.min(lo, c); hi = Math.max(hi, c); }
        }
        if (hi <= lo) return 50;
        return clamp((last - lo) / (hi - lo) * 100);
    }

    /** 量能强度: 今日成交/20日均量, [0.5,2] → 0-100。 */
    private static double volumeIntensity(List<? extends KLineBar> bars) {
        int n = bars.size();
        double today = bars.get(n - 1).volume();
        double sum = 0;
        for (int i = n - 20; i < n; i++) sum += bars.get(i).volume();
        double avg = sum / 20;
        if (avg <= 0) return Factor.NEUTRAL;
        return clamp((today / avg - 0.5) / (2 - 0.5) * 100);
    }

    /**
     * 量价背离强度 (0-100): 价量同向→0, 价量反向→100。
     *
     * <p>20日价格变化率 vs 近5日/20日均量变化率之差 × 150, clamp [0,100]。
     * 价涨量缩 = 衰竭信号, 价跌量增 = 吸筹信号 — 都是高背离强度。
     */
    private static double volPriceDivergence(List<? extends KLineBar> bars) {
        int n = bars.size();
        double pNow = bars.get(n - 1).close().doubleValue();
        double pPast = bars.get(n - 20).close().doubleValue();
        if (pPast <= 0) return Factor.NEUTRAL;
        double pChg = (pNow - pPast) / pPast;

        double vSum5 = 0, vSum20 = 0;
        for (int i = n - 5; i < n; i++) vSum5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vSum20 += bars.get(i).volume();
        double vAvg5 = vSum5 / 5;
        double vAvg20 = vSum20 / 20;
        if (vAvg20 <= 0) return Factor.NEUTRAL;
        double vChg = (vAvg5 - vAvg20) / vAvg20;

        // 背离 = 价变化率 − 量变化率; 同向→0, 反向→非零
        double div = pChg - vChg;
        return clamp(Math.abs(div) * 150);
    }

    // ═══════════════════════════════════════════════════
    // 艾古理论因子
    // ═══════════════════════════════════════════════════

    /** 原始动量(约半年收益%)。 */
    private static double momentumRaw(List<? extends KLineBar> bars) {
        double now = bars.get(bars.size() - 1).close().doubleValue();
        double past = bars.get(bars.size() - 120).close().doubleValue();
        if (past <= 0) return 0;
        return now / past - 1;
    }

    /** 20日动量(短期趋势)。 */
    private static double momentumRaw20(List<? extends KLineBar> bars) {
        int n = bars.size();
        double now = bars.get(n - 1).close().doubleValue();
        double past = bars.get(Math.max(0, n - 20)).close().doubleValue();
        return past > 0 ? now / past - 1 : 0;
    }

    /** 60日动量(中期趋势)。 */
    private static double momentumRaw60(List<? extends KLineBar> bars) {
        int n = bars.size();
        double now = bars.get(n - 1).close().doubleValue();
        double past = bars.get(Math.max(0, n - 60)).close().doubleValue();
        return past > 0 ? now / past - 1 : 0;
    }

    /**
     * 反者道之动: 跌幅越深→反弹概率越高。
     * <p>仅下跌才给反转分(上涨的"反转"是下行,非选股信号)。
     * 0=无反转信号, 100=极值待反弹。上涨时返回 0。
     */
    private static double reversalIntensity(double momRaw) {
        if (momRaw >= 0) return 0;              // 上涨不做反转
        double absMom = Math.abs(momRaw);        // e.g. -30% → 0.30
        return clamp(absMom / 0.50 * 100);       // -50% → 满分 100
    }

    /**
     * 庄影吸筹: 缩量窄幅整理 → 突然放量突破。
     * <p>得分 = 振幅收敛分(40) + 量能突破分(40) + 方向分(20).
     */
    private static double accumulationIntensity(List<? extends KLineBar> bars) {
        int n = bars.size();
        double todayVol = bars.get(n - 1).volume();
        double todayClose = bars.get(n - 1).close().doubleValue();
        double yesterdayClose = bars.get(n - 2).close().doubleValue();

        // 振幅收敛: 近5日振幅 / 近20日振幅
        double range5 = 0, range20 = 0;
        double hi5 = 0, lo5 = Double.MAX_VALUE, hi20 = 0, lo20 = Double.MAX_VALUE;
        for (int i = n - 5; i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi5) hi5 = h; if (l < lo5) lo5 = l;
        }
        for (int i = n - 20; i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi20) hi20 = h; if (l < lo20) lo20 = l;
        }
        range5 = hi5 > 0 ? (hi5 - lo5) / lo5 : 1;
        range20 = hi20 > 0 ? (hi20 - lo20) / lo20 : 1;
        double contraction = range20 > 0 ? 1 - range5 / range20 : 0;

        // 量能突破: 今日量 / 5日均量
        double volSum5 = 0;
        for (int i = n - 5; i < n; i++) volSum5 += bars.get(i).volume();
        double avgVol5 = volSum5 / 5;
        double volRatio = avgVol5 > 0 ? todayVol / avgVol5 : 1;

        // 方向
        double dir = yesterdayClose > 0 ? (todayClose - yesterdayClose) / yesterdayClose : 0;

        double score = clamp(contraction * 40)       // 振幅收敛 (0-40)
                     + clamp((volRatio - 1) * 20)     // 量能突破 (0-40)
                     + (dir > 0 ? 20 : dir > -0.01 ? 10 : 0);  // 方向 (0-20)
        return clamp(score);
    }

    /**
     * 路线图阶段: 基于价格分位、量比、趋势三轴定位。
     * <p>返回 0-80 分: 0=出货, 20=吸筹, 40=试盘, 60=洗盘回踩, 80=主升浪。
     * <p>覆盖全部 (position, volRatio, trend60d) 组合，避免大量股票落入盲区混沌。
     */
    private static double roadmapStage(List<? extends KLineBar> bars) {
        int n = bars.size();
        double close = bars.get(n - 1).close().doubleValue();
        double close60d = bars.get(Math.max(0, n - 60)).close().doubleValue();

        // 250日高低
        double hi250 = 0, lo250 = Double.MAX_VALUE;
        for (int i = Math.max(0, n - 250); i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi250) hi250 = h; if (l < lo250) lo250 = l;
        }
        double range250 = hi250 - lo250;
        double position = range250 > 0 ? (close - lo250) / range250 : 0.5;

        // 20日 vs 60日均量
        double vol20 = 0, vol60 = 0;
        for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
        for (int i = Math.max(0, n - 60); i < n; i++) vol60 += bars.get(i).volume();
        vol20 /= 20; vol60 /= Math.min(60, n);
        double volRatio = vol60 > 0 ? vol20 / vol60 : 1;

        // 60日涨跌
        double trend60d = close60d > 0 ? (close - close60d) / close60d : 0;

        // ── 分类 (按优先级从高到低) ──

        // 主升浪: 高位 + 放量 + 明显上涨
        if (position > 0.85 && volRatio > 1.2 && trend60d > 0.1) return 80;

        // 出货: 极高位 + 巨量 (无论涨跌, 高位天量是派发信号)
        if (position > 0.90 && volRatio > 1.5) return 0;
        // 高位退潮: 高位 + 缩量 + 不涨 → 追高动力枯竭
        if (position > 0.85 && volRatio < 0.85 && trend60d < 0.05) return 5;

        // 洗盘回踩: 中高位 + 量不萎缩太多 + 窄幅整理
        if (position > 0.70 && volRatio > 0.8 && trend60d < 0.05 && trend60d > -0.10) return 60;

        // 试盘拉升: 中位 + 放量 + 上涨
        if (position > 0.30 && volRatio > 1.0 && trend60d > 0.05) return 40;
        // 中位蓄势: 中位 + 缩量 → 等待突破 (25 分略高于吸筹)
        if (position > 0.30 && position <= 0.85 && volRatio < 0.9) return 25;

        // 吸筹: 低位 + 缩量 (经典底部特征)
        if (position < 0.30 && volRatio < 0.9) return 20;
        // 低位放量启动: 低位 + 放量 + 上涨 → 底部确认, 比普通吸筹更积极
        if (position < 0.30 && volRatio > 1.0 && trend60d > 0) return 30;

        // ── 兜底: 剩余组合用 linear 得分, 避免集中在混沌 10 ──
        // position 越高 + 趋势越弱 + 量能不足 → 越接近 0 (出货)
        // position 越低 + 放量 + 上涨 → 越接近 40 (试盘)
        // 以此避免大量股票都落在同一个 bucket
        return Math.round(clamp((1 - position) * 30 + clamp((volRatio - 0.5) * 20)
            + clamp((trend60d + 0.3) * 30)));
    }

    // ═══════════════════════════════════════════════════
    // 技术指标
    // ═══════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    private record Fund(Double roe, Double eps, Double bps, Double grossMargin,
                         Double netMargin, Double debtRatio, Double currentRatio,
                         Double revenue, Double netProfit, Double totalEquity) {}

    private static Fund parseFund(String json) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            Double roe = dbl(o, "roe");
            Double eps = dbl(o, "eps");
            Double bps = dbl(o, "bps");
            Double grossMargin = dbl(o, "grossMargin");
            Double netMargin = dbl(o, "netMargin");
            Double debtRatio = dbl(o, "debtRatio");
            Double currentRatio = dbl(o, "currentRatio");
            Double revenue = dbl(o, "revenue");
            Double netProfit = dbl(o, "netProfit");
            Double totalEquity = dbl(o, "totalEquity");

            // 旧回填数据缺 bps/grossMargin/netMargin/debtRatio/currentRatio。
            // 不加推导 — 缺失=中性50，引入推导噪声比中性更危险。

            return new Fund(roe, eps, bps, grossMargin, netMargin,
                debtRatio, currentRatio, revenue, netProfit, totalEquity);
        } catch (Exception e) { return null; }
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    /** 规模强度: log10 归一化, [10M=0, 1T=100]。 */
    private static double scaleIntensity(double amount) {
        // 10M=7, 100M=8, 1B=9, 10B=10, 100B=11, 1T=12
        double log10 = Math.log10(Math.max(amount, 1e7));
        return clamp((log10 - 7) / 5 * 100);
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }
}
