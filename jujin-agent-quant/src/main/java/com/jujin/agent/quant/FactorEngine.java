package com.jujin.agent.quant;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.FundamentalsRefreshService;
import com.jujin.agent.data.DatedLine;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.db.MarginCache;
import com.jujin.agent.data.db.ValuationCache;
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
 * 不依赖策略权重/截面排名/组合状态。计算结果写入 {@link com.jujin.agent.data.db.PrecomputedFactorStore}，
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
import com.jujin.agent.quant.FactorMath.WindowStats;
import static com.jujin.agent.quant.FactorMath.*;

public final class FactorEngine {

    private static final Logger LOG = LoggerFactory.getLogger(FactorEngine.class);

    /** 所有因子计算需要的最大 K 线根数。新增指标需更多数据时更新此值即可。 */
    static final int MAX_REQUIRED_BARS = 250;  // roadmapStage 需要最多

    /** 取数层：K 线/财报/三路缓存/真实价的读取与降级全部在 {@link FactorDataLoader}。 */
    private final FactorDataLoader data;

    @Inject
    public FactorEngine(KlineStore klineStore,
                        FinDataStore finDataStore,
                        FundamentalsRefreshService fundamentalsRefreshService,
                        AdjFactorStore adjFactorStore,
                        ConsensusCache consensusCache,
                        MarginCache marginCache,
                        ValuationCache valuationCache) {
        this.data = new FactorDataLoader(klineStore, finDataStore, fundamentalsRefreshService,
            adjFactorStore, consensusCache, marginCache, valuationCache);
    }

    /**
     * 设为 true 时该线程的所有因子仅用本地缓存数据，不发起网络请求（预计算/回测补算用）。
     *
     * <p>ThreadLocal 而非全局标志（修复）：FactorEngine 是 IoC 单例，两个并发回测补算
     * 共享同一实例 — 全局 volatile 下 A 的 finally setCacheOnly(false) 会把 B 的补算
     * 切回非缓存模式，B 可能触发 FundamentalsRefreshService.ensureFresh 网络调用，
     * 破坏"回测零网络"契约。compute 在调用线程内同步执行，ThreadLocal 语义安全。
     * 标志本体在 {@link FactorDataLoader}（取数层）里。
     */
    public void setCacheOnly(boolean v) { data.setCacheOnly(v); }

    /** 算某股票在 asOf 时点的全部客观因子强度。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf) {
        return computeWithData(stock, asOf, data.loadWindow(stock, asOf));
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
     * 批量计算 — 支持外部传入预加载的基本面 + 一致预期 + 融资融券 + 估值历史。
     *
     * <p>一致预期/两融/估值是<b>逐日采集</b>的数据（见 ConsensusCollector / MarginCollector /
     * ValuationCollector），全市场 5534 只 × 3 路 —— 与基本面同批预加载，避免并发查文件。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                     List<String> fundLines,
                                                     List<ConsensusCache.Snapshot> consensus,
                                                     List<MarginCache.MarginRecord> margin,
                                                     List<ValuationCache.ValuationRecord> valuation) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate last = dates.get(dates.size() - 1);

        var allBars = data.queryBars(code, dates.get(0), last);
        if (allBars == null || allBars.isEmpty()) return Map.of();

        return computeBatch(stock, dates, fundLines, allBars, consensus, margin, valuation);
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
        var allBars = data.queryBars(code, first, last);
        if (allBars == null || allBars.isEmpty()) return Map.of();

        return computeBatch(stock, dates, fundLines, allBars);
    }



    /**
     * 批量计算 — 外部传入全量 K 线（无一致预期/两融）。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                       List<String> fundLines,
                                                       List<KLineBar> allBars) {
        return computeBatch(stock, dates, fundLines, allBars, null, null, null);
    }

    /**
     * 批量计算 — 外部传入全量预加载数据（基本面 + K 线 + 一致预期 + 融资融券）。
     *
     * <p>全市场预计算入口：5534 只股票各自的数据只加载一次（文件/H2），
     * 在内存中逐日切片计算。逐日调用 {@link #computeWithData}（纯内存运算，无前视）。
     */
    public Map<LocalDate, StockFactors> computeBatch(StockIdentity stock, List<LocalDate> dates,
                                                       List<String> fundLines,
                                                       List<KLineBar> allBars,
                                                       List<ConsensusCache.Snapshot> consensus,
                                                       List<MarginCache.MarginRecord> margin,
                                                       List<ValuationCache.ValuationRecord> valuation) {
        if (dates.isEmpty()) return Map.of();
        String code = stock.code();
        LocalDate last = dates.get(dates.size() - 1);

        // 检查 K 线是否足够各指标计算，不足时打一次日志
        checkInsufficientBars(code, allBars.size());

        // 基本面：优先使用外部传入的预加载数据（JSON 行 → FundLine，每股票一次解析）；
        // null 时由取数层从 H2 加载并解析（含并发配额）
        List<FundLine> parsedFunds = fundLines == null ? null : parseFundLines(fundLines);

        // 一次 IO：基本面 + 三路缓存 + 真实价窗口都交给取数层（逐日在内存切片）
        var range = data.preloadRange(stock, dates.get(0), last, allBars, parsedFunds,
            consensus, margin, valuation);
        // null = 等待 H2 配额时被中断（取数层已恢复中断标志）
        if (range == null) return Map.of();

        // 逐日计算（内存操作，无 IO）
        Map<LocalDate, StockFactors> results = new HashMap<>();
        for (LocalDate d : dates) {
            try {
                // 截至 d 日的窗口（二分截断，无未来信息）；当日无 K 线时跳过
                var w = data.windowAt(range, d);
                if (w.stats() == null) continue;

                var sf = computeWithData(stock, d, w);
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
     * 纯因子计算（数据已加载好，只做数学运算）。
     * 与 {@link #compute} 的计算逻辑完全一致，区别是不再查 IO。
     *
     * <p>只计算策略因子（动量/估值/质量/成长/情绪/资金流等）。
     * 技术指标（MACD/RSI/KDJ/Bollinger）由 {@link TechPrecomputeService} 独立计算。
     */
    /**
     * 纯因子计算（数据已加载好，只做数学运算）。
     * 与 {@link #compute} 的计算逻辑完全一致，区别是不再查 IO。
     *
     * <p>只计算策略因子（动量/估值/质量/成长/情绪/资金流等）。
     * 技术指标（MACD/RSI/KDJ/Bollinger）由 {@link TechPrecomputeService} 独立计算。
     *
     * @param w 截至 asOf 的窗口输入（K 线数组 + 窗口统计 + 真实价 + 三路缓存），
     *          由 {@link FactorDataLoader} 一次取齐；{@code w.stats() == null} 表示该日无 K 线
     */
    private StockFactors computeWithData(StockIdentity stock, LocalDate asOf,
                                         FactorDataLoader.Window w) {
        WindowStats s = w.stats();
        double[] close = w.close(), high = w.high(), low = w.low(), vol = w.volume();
        long[] days = w.days();
        double rawClose = w.rawClose();
        List<FundLine> fundLines = w.funds();
        List<ConsensusCache.Snapshot> consensus = w.consensus();
        List<MarginCache.MarginRecord> margin = w.margin();
        List<ValuationCache.ValuationRecord> valuation = w.valuation();

        Map<Factor, Double> f = new EnumMap<>(Factor.class);
        String code = stock.code();

        if (s != null && s.close > 0) {
            // 估值用真实价：s.close 是前复权价（含 asOf 之后分红的未来信息，
            // 历史 asOf 点的 adj 价会被事后改写）；动量/形态类继续用前复权。
            // raw 缺失时回退 adj（行为不变）。
            double price = rawClose > 0 ? rawClose : s.close;
            if (s.n >= 120) {
                f.put(Factor.MOMENTUM, momentumIntensity(s));
                f.put(Factor.REL_MOMENTUM, relMomentumIntensity(s, asOf));
                f.put(Factor.PRICE52W, price52wIntensity(s));
            }
            if (s.n >= 20) {
                f.put(Factor.VOLUME, volumeIntensity(s));
            }
            if (s.n >= 120) {
                f.put(Factor.REVERSAL, reversalIntensity(momentumRaw(s)));
            }
            if (s.n >= 60) {
                f.put(Factor.ACCUMULATION, accumulationIntensity(s));
            }
            if (s.n >= 250) {
                f.put(Factor.ROADMAP, roadmapStage(s));
                f.put(Factor.HORIZON_DIST, horizonDistance(s));
                f.put(Factor.WAVE_POSITION, wavePosition(s, bullRelax(asOf)));
            }
            if (s.n >= 120) {
                f.put(Factor.EFFECTIVE_VOLUME, effectiveVolume(s, close));
                f.put(Factor.CONSOL_ZONE, consolidationZone(s, close));
            }
            if (s.n >= 120) {
                // 艾古形态三件套（2026-10-20 量化方案）：基座 → 阴出 → 阳现。
                // 供 aigu-base 等"形态还原"门控使用；现行 aigu 门控不读这三个因子。
                var pm = com.jujin.agent.quant.AiguPatternMetrics.structure(close, high, low, vol, s.n);
                f.put(Factor.AIGU_BASE, com.jujin.agent.quant.AiguPatternMetrics.baseScore(pm.base()));
                f.put(Factor.AIGU_BEAR, com.jujin.agent.quant.AiguPatternMetrics.bearScore(pm.bear()));
                f.put(Factor.AIGU_STRIKE, com.jujin.agent.quant.AiguPatternMetrics.strikeScore(pm.strike()));
                // 缩量回调腿（逆击分的回调部分单独量化）— 供"强势回调续涨"门控作必要条件
                var pmPull = com.jujin.agent.quant.AiguPatternMetrics.pullback(close, vol, s.n);
                f.put(Factor.AIGU_PULLBACK, com.jujin.agent.quant.AiguPatternMetrics.pullbackScore(pmPull));
            }
            if (s.n >= 60) {
                f.put(Factor.VOLUME_STRUCTURE, volumeStructure(s, vol));
            }
            if (s.n >= 60) {
                f.put(Factor.PATTERN_123, pattern123Intensity(close, vol, s.n));
                f.put(Factor.ANOMALY, anomalyIntensity(s, close, low, days,
                    benchmarkDailyReturns(asOf)));
            }
            if (s.n >= 20) {
                f.put(Factor.COUNTER_STRIKE, counterStrikeIntensity(close, high, vol, s.n));
                f.put(Factor.BEAR_STRIKE, bearStrikeIntensity(s, close, high, vol));
                f.put(Factor.VOL_PRICE_DIR, volPriceDirection(s));
                f.put(Factor.VOL_UNIFORM, volumeUniformity(s));
                f.put(Factor.BIDIR_DIVERGE, bidirDivergence(close, vol, s.n));
                f.put(Factor.SELLER_OVERHANG, sellerOverhang(s, close, high, vol));
                f.put(Factor.MOMENTUM_CLIMAX, momentumClimax(close, vol, s.n));
            }
            boolean latestLossMaking = latestHasLoss(fundLines);
            Double ttmEps = ttmEpsFromFundLines(fundLines);
            if (!latestLossMaking && ttmEps != null && ttmEps > 0) {
                double ttmPe = price / ttmEps;
                f.put(Factor.PE, peIntensity(ttmPe));
                // 合成 PEG = TTM PE / 最新季净利增速（GARP 核心，全历史可用、无前视）
                // 仅 G>0 时计算：负增长已由 EPS_GROWTH(0.20) 强惩罚，PEG 专注
                // 衡量"成长股的估值合理性"，避免变成二元信号（实测 G≤0→100 占 60%）
                Double growthPct = fundLines != null && !fundLines.isEmpty()
                    && fundLines.get(fundLines.size() - 1).fund() != null
                    ? fundLines.get(fundLines.size() - 1).fund().netProfitYoy()
                    : null;
                if (growthPct != null && growthPct > 0) {
                    double peg = ttmPe / growthPct;
                    f.put(Factor.PEG, clamp(peg / 3.0 * 100));
                }
            }
            computeFundamentals(fundLines, price, f);

            // 一致预期因子（数据层已预加载；内部按 asOf 截断，无前视）
            computeConsensus(consensus, margin, price, asOf, f);

            // 估值历史分位（东财日频 PE 序列，仅用 ≤ asOf 的窗口）
            computeValuationPercentile(valuation, price, f);
        }

        // 交互因子
        if (f.containsKey(Factor.CASH_QUALITY) && f.containsKey(Factor.ROE)) {
            f.put(Factor.TRUE_PROFIT, Math.min(f.get(Factor.CASH_QUALITY), f.get(Factor.ROE)));
        }
        if (s != null && s.n >= 120) {
            double m20 = momentumRaw20(s);
            double m60 = momentumRaw60(s);
            // 带宽 ±0.3（原 ±0.2，强势日 43% 饱和在 100）
            f.put(Factor.MOMENTUM_ACCEL, clamp((m20 - m60 + 0.3) / 0.6 * 100));
        }
        return StockFactors.of(f);
    }


    // ═══════════════════════════════════════════════════
    // WindowStats — 一次扫描产出全部 K 线窗口中间量
    // ═══════════════════════════════════════════════════

    /**
     * 截至某日的 K 线窗口统计 —— 一次倒序扫描 [n-250, n) 产出全部窗口中间量，
     * 供各 K 线因子共享。替代旧的逐因子重复窗口扫描（约 80 次 → 1 次/天/股）。
     *
     * <p>所有字段与原逐因子实现逐一对齐（公式不变，仅合并数据来源）：
     * <ul>
     *   <li>close* = 窗口起点收盘（动量/趋势用）</li>
     *   <li>hi* / lo* = 窗口内 high/low 极值；hiClose250/loClose250 = 250 日 close 极值</li>
     *   <li>vol* = 窗口内成交量总和；volSq20 = 20 日量平方和（CV 用）</li>
     *   <li>vwap60 = 60 日量加权均价；volAbove120 = 120 日内 high&gt;close 的量总和</li>
     *   <li>ema250 = 250 日 EMA（正序递推）；upDays5 = 近 5 日收涨天数</li>
     * </ul>
     */






    // ═══════════════════════════════════════════════════
    // 基本面: PB/ROE/毛利/净利/负债/流动 + PS + 股息 + 成长 + 稳定性
    // ═══════════════════════════════════════════════════

    private void computeFundamentals(List<FundLine> lines, double price,
                                      Map<Factor, Double> f) {
        if (lines == null || lines.isEmpty()) return;

        // 最新一期基本面快照（已预解析，不再重复 parseFund）
        FundLine latestLine = lines.get(lines.size() - 1);
        Fund latest = latestLine.fund();
        // 负净资产闸门: 资不抵债则所有盈利/估值因子归零
        boolean insolvent = latest != null
            && latest.totalEquity != null && latest.totalEquity <= 0;
        if (latest != null) {

            if (latest.bps != null && latest.bps > 0) {
                f.put(Factor.PB, insolvent ? 0 : pbIntensity(price / latest.bps));
            }
            f.put(Factor.ROE, insolvent ? 0 : (latest.roe != null
                    ? pctIntensity(annualizeRoe(latestLine.reportDate(), latest.roe), 40) : null));
            if (latest.grossMargin != null) f.put(Factor.GROSS_MARGIN, insolvent ? 0 : pctIntensity(latest.grossMargin, 60));
            if (latest.netMargin != null) f.put(Factor.NET_MARGIN, insolvent ? 0 : pctIntensity(latest.netMargin, 40));
            if (latest.debtRatio != null) f.put(Factor.DEBT, insolvent ? 0 : pctIntensity(latest.debtRatio, 100));
            if (latest.currentRatio != null) f.put(Factor.CURRENT_RATIO, insolvent ? 0 : pctIntensity(latest.currentRatio, 3));

            // PS 市销率: shares=netProfit/EPS → PS=price/(revenue/shares)
            // 注意: revenue 为累计口径, 需年化后再算 (Q1 下不年化 PS 会虚高 4 倍)
            if (!insolvent
                    && latest.revenue != null && latest.revenue > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && latest.eps != null && latest.eps > 0) {
                double shares = latest.netProfit / latest.eps;
                double revenuePerShare = annualizeCumulative(latestLine.reportDate(), latest.revenue) / shares;
                if (revenuePerShare > 0) {
                    double ps = price / revenuePerShare;
                    f.put(Factor.PS, psIntensity(ps));
                }
            }

            // 股息率: 年报 EPS × 30% 估算每股股息（A股平均分红率）
            // 仅对企业有持续盈利的股票生效; EPS≤0 的不参与
            // 注意: EPS 为累计口径, 需年化 (Q1 下不年化股息率会虚低 4 倍)
            if (latest.eps != null && latest.eps > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && price > 0) {
                double estDividend = annualizeCumulative(latestLine.reportDate(), latest.eps) * 0.30;
                double yield = estDividend / price * 100;
                f.put(Factor.DIVIDEND, pctIntensity(yield, 5)); // 5%=满分
            }
        }

        // 成长: 匹配同季 (mm-dd) 做 YoY
        if (insolvent) zeroOut(f, Factor.EPS_GROWTH, Factor.REV_GROWTH, Factor.STABILITY,
            Factor.REVENUE_SCALE,
            Factor.TRUE_PROFIT, Factor.CASH_QUALITY,
            Factor.ACCUMULATION, Factor.ROADMAP);
        else {
            computeGrowth(lines, f);
            computeStability(lines, f);

            // 规模因子 + 深度质量因子（12字段补全后新增）
            // 注意: revenue 为累计口径, 年化后再做规模/周转 (Q1 下不年化规模分会被砍到 1/4)
            if (latest != null) {
                Double annualRevenue = latest.revenue != null && latest.revenue > 0
                        ? annualizeCumulative(latestLine.reportDate(), latest.revenue) : null;
                if (annualRevenue != null) {
                    f.put(Factor.REVENUE_SCALE, scaleIntensity(annualRevenue));
                }
                // 深度质量: 从 JSON 提取 balance sheet + cash flow 字段（仅最新一期，每日一次解析可接受）
                String latestJson = latestLine.rawJson();
                computeDeepQuality(latestJson, annualRevenue, latest.netProfit, latest.eps, f);
            }
        }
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

            // Asset turnover = revenue / totalAssets
            if (ta != null && ta > 0 && revenue != null && revenue > 0) {
                double turnover = revenue / ta;
                f.put(Factor.ASSET_TURNOVER, clamp(turnover / 3.0 * 100));
            }
            // Cash quality = opCashFlowPerShare / eps
            if (ocfs != null && eps != null && eps > 0) {
                double cq = ocfs / eps;
                // 带宽 [0,2]（原 cq×100 无上限，实测 60-80% 双峰饱和在 0/100）
                f.put(Factor.CASH_QUALITY, clamp(cq / 2.0 * 100));
            }
        } catch (Exception ignored) {}
    }


    // ═══════════════════════════════════════════════════
    // 去重/排序/解析
    // ═══════════════════════════════════════════════════

    private void computeGrowth(List<FundLine> sorted,
                                Map<Factor, Double> f) {
        if (sorted.size() < 2) return;

        var latest = sorted.get(sorted.size() - 1);
        String mmdd = latest.reportDate().toString().substring(5, 10);
        String year = latest.reportDate().toString().substring(0, 4);
        Fund latestFund = latest.fund();
        if (latestFund == null) return;

        for (int i = sorted.size() - 2; i >= 0; i--) {
            var cand = sorted.get(i);
            String cMmdd = cand.reportDate().toString().substring(5, 10);
            String cYear = cand.reportDate().toString().substring(0, 4);
            if (cMmdd.equals(mmdd) && !cYear.equals(year)) {
                Fund yearAgo = cand.fund();
                if (yearAgo == null) break;
                if (latestFund.eps != null && yearAgo.eps != null && yearAgo.eps > 0) {
                    double growth = (latestFund.eps - yearAgo.eps) / yearAgo.eps;
                    f.put(Factor.EPS_GROWTH, pctIntensity(growth * 100, 50));
                    // 增速加速度(环比改善): 最新期YoY − 上期(去年)YoY — 捕获增速反转
                    // (药明康德 2024Q1 -11% → 2025Q1 +89%: 静态增速低分但改善+100pp → 高分)
                    for (int j = i - 1; j >= 0; j--) {
                        var cand2 = sorted.get(j);
                        if (cand2.reportDate().toString().substring(5, 10).equals(cMmdd)
                            && !cand2.reportDate().toString().substring(0, 4).equals(cYear)) {
                            Fund twoYearsAgo = cand2.fund();
                            if (twoYearsAgo != null && twoYearsAgo.eps != null && twoYearsAgo.eps > 0) {
                                double prevGrowth = (yearAgo.eps - twoYearsAgo.eps) / twoYearsAgo.eps;
                                double accelPp = (growth - prevGrowth) * 100;  // 百分点
                                f.put(Factor.GROWTH_ACCEL, pctIntensity(accelPp, 100));
                            }
                            break;
                        }
                    }
                } else {
                    // 回退: 同源 netProfitYoy（原 SECTOR_EARNINGS 数据源，已预解析到 Fund），
                    // 保证 SECTOR_EARNINGS→EPS_GROWTH 合并后覆盖率一致（~98%）
                    if (latestFund.netProfitYoy != null) {
                        f.put(Factor.EPS_GROWTH, pctIntensity(Math.max(latestFund.netProfitYoy, 0), 50));
                    }
                }
                if (latestFund.revenue != null && yearAgo.revenue != null && yearAgo.revenue > 0) {
                    double growth = (latestFund.revenue - yearAgo.revenue) / yearAgo.revenue;
                    f.put(Factor.REV_GROWTH, pctIntensity(growth * 100, 50));
                }
                break;
            }
        }
    }

    // ═══════════════════════════════════════════════════
    // 一致预期 × 融资融券（数据层已预加载，此处纯内存运算）
    // ═══════════════════════════════════════════════════

    /**
     * 一致预期 / 两融因子 — 数据由 {@link #computeBatch} 预加载传入。
     *
     * <ul>
     *   <li>{@link Factor#EXPECT_PEG} — 预期PEG = 次年预期PE / 一致预期EPS增速(%)：
     *       与 {@link Factor#PEG} 同口径（越高=越贵，强度=peg/3×100 截断）。仅增速&gt;0 计算。</li>
     *   <li>{@link Factor#EXPECT_REVISION} — 预期修正 = 同财年EPS预测 vs 20日前 的变化率：
     *       上修=乐观（高分）。</li>
     *   <li>{@link Factor#MARGIN_NET_BUY} — 融资净买入(5日累计, 亿)：杠杆资金流入方向。</li>
     *   <li>{@link Factor#MARGIN_BAL_RATIO} — 融资余额/流通市值(%)：杠杆拥挤度（越高越拥挤）。</li>
     * </ul>
     */
    private void computeConsensus(List<ConsensusCache.Snapshot> consensus,
                                  List<MarginCache.MarginRecord> margin,
                                  double price, LocalDate asOf, Map<Factor, Double> f) {
        if (consensus == null || consensus.isEmpty() || price <= 0) return;

        // 最新采集日（≤ asOf；回测逐日调用时列表含未来快照，必须按日过滤，否则前视）
        ConsensusCache.Snapshot latest = null;
        for (var s : consensus) {
            if (!s.date().isAfter(asOf)) latest = s;
        }
        if (latest == null) return;

        // ① EXPECT_PEG：最近两个财年的预期 EPS 增速 + 次年预期 PE
        //    取财年最小的两年（最近可得），EPS 升序（querySnapshots 已按财年升序）
        var eps = latest.records().stream()
            .filter(r -> r.eps() != null && r.eps() > 0)
            .sorted(java.util.Comparator.comparing(ConsensusCache.ConsensusRecord::fiscalYear))
            .toList();
        if (eps.size() >= 2) {
            double g = (eps.get(1).eps() - eps.get(0).eps()) / eps.get(0).eps() * 100;  // 明年 vs 今年
            if (g > 0) {
                double fwdPe = price / eps.get(1).eps();
                double peg = fwdPe / g;
                // 与 Factor.PEG 同口径（越高=越贵），符号由策略权重决定
                f.put(Factor.EXPECT_PEG, clamp(peg / 3.0 * 100));
            }
        }

        // ② EXPECT_REVISION：同财年 EPS 预测 vs ~20 日前的变化率（财年对齐，避免跨年比较）
        LocalDate refDate = latest.date().minusDays(20);
        ConsensusCache.Snapshot pastSnap = null;
        for (var s : consensus) {
            if (!s.date().isAfter(refDate)) pastSnap = s;
        }
        if (pastSnap != null && !eps.isEmpty()) {
            var pastByFy = new java.util.HashMap<String, Double>();
            for (var r : pastSnap.records()) {
                if (r.eps() != null && r.eps() > 0) pastByFy.put(r.fiscalYear(), r.eps());
            }
            for (var nowRec : eps) {
                Double pastEps = pastByFy.get(nowRec.fiscalYear());
                if (pastEps != null && pastEps > 0) {
                    double rev = (nowRec.eps() - pastEps) / pastEps * 100;   // %
                    f.put(Factor.EXPECT_REVISION, clamp((rev + 5) / 10 * 100));  // ±5% → 0/100
                    break;
                }
            }
        }

        // ③④ 两融（取 ≤ asOf 的最新一条）
        if (margin != null && !margin.isEmpty()) {
            var latestM = margin.stream()
                .filter(m -> !m.date().isAfter(asOf))
                .reduce((a, b) -> b)
                .orElse(null);
            if (latestM != null) {
                if (latestM.financeNetBuy5D() != null) {
                    f.put(Factor.MARGIN_NET_BUY,
                        clamp((latestM.financeNetBuy5D().doubleValue() + 5) / 10 * 100));  // ±5亿 → 0/100
                }
                if (latestM.ratioPct() != null) {
                    f.put(Factor.MARGIN_BAL_RATIO,
                        clamp(latestM.ratioPct().doubleValue() / 5 * 100));  // 0-5% → 0-100
                }
            }
        }
    }

    /**
     * 估值历史分位 — 当前 PE-TTM 在该股自身历史窗口内的百分位（0-100，越高越贵）。
     *
     * <p>数据来自 {@code market/valuation/{code}.jsonl}（东财日频 PE/PB 序列，
     * 首次深度≈2 年，之后逐日增量）。与同期 PE 因子相比，本因子消除行业/风格差异，
     * 回答"相对自己贵不贵"。
     *
     * <p>样本门槛 120 根（约半年）：样本不足时<strong>不输出</strong>该因子，
     * 避免短窗口分位抖动（新上市股自然缺失）。
     */
    private void computeValuationPercentile(List<ValuationCache.ValuationRecord> valuation,
                                            double price, Map<Factor, Double> f) {
        if (valuation == null || valuation.size() < 120) return;
        var pes = new ArrayList<Double>(valuation.size());
        for (var r : valuation) {
            if (r.peTtm() != null) {
                double v = r.peTtm().doubleValue();
                if (v > 0) pes.add(v);   // 亏损股 PE 为负/空，剔除
            }
        }
        if (pes.size() < 120) return;
        double cur = pes.get(pes.size() - 1);   // 序列按日期升序，末位=最新（≤ asOf）
        int below = 0;
        for (double v : pes) if (v <= cur) below++;
        f.put(Factor.PE_PCTL, clamp((double) below / pes.size() * 100));
    }

    private void computeStability(List<FundLine> sorted,
                                   Map<Factor, Double> f) {
        var roes = new ArrayList<Double>();
        for (var e : sorted) {
            Fund fu = e.fund();
            if (fu != null && fu.roe != null) roes.add(annualizeRoe(e.reportDate(), fu.roe));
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







    /**
     * 相对强度因子: 个股120日收益 − 市场(000905)120日收益。
     * 消除"大盘普涨段的绝对动量虚高"与"市场转弱期的逆势追高" —
     * 动量策略在 Q4 市场转弱仍买入强势股的亏损场景下自动衰减。
     */
    private double relMomentumIntensity(WindowStats s, LocalDate asOf) {
        double ret = momentumRaw(s);
        double mktRet = benchmarkMomentum(asOf);
        double rel = ret - mktRet;
        return clamp((rel + 0.3) / (0.5 + 0.3) * 100);
    }

    /** 基准指数截至 asOf 的 120 日收益（缓存 per 交易日；失败不缓存，下次重算）——取数在 loader。 */
    private double benchmarkMomentum(LocalDate asOf) {
        return data.benchmarkMomentum(asOf);
    }

    /** 基准指数日收益表（缓存 per 交易日，近 90 日）— ANOMALY 逆常性对齐用，取数在 loader。 */
    private Map<LocalDate, Double> benchmarkDailyReturns(LocalDate asOf) {
        return data.benchmarkDailyReturns(asOf);
    }




    // ═══════════════════════════════════════════════════
    // 艾古理论因子
    // ═══════════════════════════════════════════════════







    /**
     * 路线图历史峰值: 近3月 ROADMAP 曾达到的最高阶段。
     *
     * <p>注：曾到过的高度由 PRICE52W 承担（52周价位，原 ROADMAP_PEAK 已合并移除）。
     */





    // ═══════════════════════════════════════════════════
    // 技术指标
    // ═══════════════════════════════════════════════════

    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    record Fund(Double roe, Double eps, Double bps, Double grossMargin,
                         Double netMargin, Double debtRatio, Double currentRatio,
                         Double revenue, Double netProfit, Double totalEquity,
                         Double netProfitYoy) {}

    /** 预解析的基本面行：reportDate + Fund 对象 + 原始 JSON（深度质量字段用）。 */
    record FundLine(LocalDate reportDate, LocalDate announceDate, Fund fund, String rawJson) {}















    /** 牛市放宽系数: 基准(000905)120日动量 >15% → 0(牛市完全不降分, 恢复原始红5末升高分), 否则 1.0。
     *  2026-08-20 实验: 阈值 15%→5% 负优化(全程 aigu +156.09%→+59.24%, value -73pp, garp -47pp, momentum -12pp;
     *  2025 段 aigu 略升但 garp -24pp / momentum -11pp), 已回退 15%。 */
    private double bullRelax(LocalDate asOf) {
        return benchmarkMomentum(asOf) > 0.15 ? 0.0 : 1.0;
    }


    static final double NEUTRAL = Factor.NEUTRAL;
}
