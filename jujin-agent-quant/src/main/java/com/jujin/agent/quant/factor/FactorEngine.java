package com.jujin.agent.quant.factor;

import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.service.FundamentalsRefreshService;
import com.jujin.freeway.ioc.annotation.Inject;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * 客观因子引擎 — 从本地缓存一次性算出 {@link StockFactors}(各因子 0-100 强度)。
 *
 * <p><strong>预处理 Step 1（策略因子）</strong>：本类所有因子都是原始 K 线 + 基本面的纯数学变换，
 * 不依赖策略权重/截面排名/组合状态。计算结果写入 {@link com.jujin.agent.storage.db.FactorStorePort}，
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
import static com.jujin.agent.quant.factor.FactorMath.*;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.MarginRecord;
import com.jujin.agent.storage.port.Snapshot;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.agent.storage.port.ConsensusPort;
import com.jujin.agent.storage.port.AdjFactorPort;

public final class FactorEngine {

    private static final Logger LOG = LoggerFactory.getLogger(FactorEngine.class);

    /** 所有因子计算需要的最大 K 线根数。新增指标需更多数据时更新此值即可。 */
    static final int MAX_REQUIRED_BARS = 250;  // roadmapStage 需要最多

    /** 取数层：K 线/财报/三路缓存/真实价的读取与降级全部在 {@link FactorDataLoader}。 */
    private final FactorDataLoader data;

    @Inject
    public FactorEngine(KlineReadPort klineStore,
                        FundamentalPort finDataStore,
                        FundamentalsRefreshService fundamentalsRefreshService,
                        AdjFactorPort adjFactorStore,
                        ConsensusPort consensusCache,
                        MarginPort marginCache,
                        ValuationPort valuationCache) {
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
                                                     List<Snapshot> consensus,
                                                     List<MarginRecord> margin,
                                                     List<ValuationRecord> valuation) {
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
                                                       List<Snapshot> consensus,
                                                       List<MarginRecord> margin,
                                                       List<ValuationRecord> valuation) {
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
        Map<Factor, Double> f = new EnumMap<>(Factor.class);
        var ctx = new FactorContext(w, asOf, data, f);

        // 计算顺序 = 枚举声明顺序：个别因子依赖前面已产出的值（如 TRUE_PROFIT 读
        // CASH_QUALITY / ROE），因此不要改成并行或按分类分组。
        for (Factor factor : Factor.values()) {
            Double v = factor.calc().calc(ctx);
            if (v != null) f.put(factor, v);
        }
        return StockFactors.of(f);
    }








    // ── 因子公式已收进 Factor 枚举常量的计算器（FactorCalc），本类不再持有 ──
    // 基本面 / 成长 / 稳定 / 深度质量 / 一致预期 / 两融 / 估值分位的共享中间量
    // 由 FactorContext 记忆化，逐个因子的算法见 Factor 声明处。







    // （相对强度/基准指数取数已分别收进 Factor.REL_MOMENTUM 的计算器与 FactorContext）

















    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    record Fund(Double roe, Double eps, Double bps, Double grossMargin,
                         Double netMargin, Double debtRatio, Double currentRatio,
                         Double revenue, Double netProfit, Double totalEquity,
                         Double netProfitYoy) {}

    /** 预解析的基本面行：reportDate + Fund 对象 + 原始 JSON（深度质量字段用）。 */
    record FundLine(LocalDate reportDate, LocalDate announceDate, Fund fund, String rawJson) {}

















    static final double NEUTRAL = Factor.NEUTRAL;
}
