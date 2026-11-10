package com.jujin.agent.quant.score;

import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.market.index.StockInfoIndex;
import com.jujin.agent.quant.contract.UniverseFilter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import com.jujin.agent.quant.factor.Factor;
import com.jujin.agent.quant.factor.StockFactors;
import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StrategyDef;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.FactorStorePort;

/**
 * 全量A股量化评分引擎 — 无 LLM，基于多因子引擎 {@link FactorEngine} 对每只股票打分。
 *
 * <h3>架构（因子共享 · 哲学分立）</h3>
 * <pre>
 *   客观因子层 (FactorEngine, 共享)  →  策略读取层 (StrategyDef, 带符号因子权重)
 *   PE/PB/ROE/成长/稳定性/动量/52周/量能/量价背离/情绪/资金流/板块/股息率
 *        │
 *        ├─ 价值 : PE/PB/动量/52周读负号(逆向+便宜), ROE/稳定/健康读正号
 *        ├─ GARP : 成长+合理估值+质量, 动量轻度正
 *        └─ 动量 : 价格/量能/盈利动量/情绪/资金流全正, 估值权重0
 * </pre>
 */
public final class BatchScoreEngine {

    private static final Logger LOG = LoggerFactory.getLogger(BatchScoreEngine.class);

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KlineReadPort klineStore;
    private final FactorStorePort precomputedStore;

    @Inject
    public BatchScoreEngine(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                              KlineReadPort klineStore, FactorStorePort precomputedStore) {
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.precomputedStore = precomputedStore;
    }

    public List<StockScore> scoreAll(int maxStocks, String strategy) {
        var all = stockInfoIndex.allCnCodes();
        LOG.info("Scoring {} CN stocks, strategy={}...", all.size(), strategy);

        long start = System.currentTimeMillis();
        var results = new ArrayList<StockScore>(all.size());
        int failed = 0;

        for (String code : all) {
            try {
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) continue;
                var score = scoreStock(identity);
                if (score != null) results.add(score);
            } catch (Exception e) {
                failed++;
                if (failed <= 5) LOG.debug("Score failed for {}: {}", code, e.getMessage());
            }
        }

        results.sort((a, b) -> Double.compare(b.compositeFor(strategy), a.compositeFor(strategy)));

        if (maxStocks > 0 && results.size() > maxStocks)
            results = new ArrayList<>(results.subList(0, maxStocks));

        long elapsed = System.currentTimeMillis() - start;
        LOG.info("Scored {} stocks ({} failed) in {}ms", results.size(), failed, elapsed);
        return results;
    }

    public List<StockScore> scoreAll(int maxStocks) {
        return scoreAll(maxStocks, "value");
    }

    /** 单只股票评分。返回 null 表示数据不足以评分或不可交易。 */
    public StockScore scoreStock(StockIdentity stock) {
        var info = stockInfoIndex.getCore(stock);
        if (info == null) return null;
        String name = info.name();
        var today = LocalDate.now();
        // 选股宇宙与回测 DefaultFilter 同口径：ST/上市≥60天/近20日均额>1000万。
        // 旧实现只查 ST 名 + 30 天新鲜度，次新/僵尸股可混入批量推荐（回测根本不会买）。
        var universe = UniverseFilter.defaultFilter();
        if (universe.isStStock(name)) return null;
        if (!universe.isTradeable(stock.code(), name, today, stockInfoIndex, klineStore)) return null;
        if (!universe.isLiquid(stock.code(), today, klineStore)) return null;
        String industry = info.industry();

        StockFactors factors = loadFactors(stock, LocalDate.now());

        // 数据新鲜度: 最新K线距今>30自然日 → 可能停牌/退市, 排除
        var latestDate = klineStore.latestDate(stock.code(), stock.market(), KlinePeriod.DAILY);
        if (latestDate.isPresent() && ChronoUnit.DAYS.between(latestDate.get(), LocalDate.now()) > 30) {
            return null;
        }

        if (factors.available() < 3) return null;

        double valueScore    = StrategyDef.VALUE.score(factors);
        double garpScore     = StrategyDef.GARP.score(factors);
        double momentumScore = StrategyDef.MOMENTUM.score(factors);
        double aiguScore     = StrategyDef.AIGU.score(factors);
        double bearStrike     = factors.get(Factor.BEAR_STRIKE);
        double counterStrike  = factors.get(Factor.COUNTER_STRIKE);
        double consolZone     = factors.get(Factor.CONSOL_ZONE);
        // 路线图阶段与回测同口径（has→强度值，缺失→10）；旧实现恒写 10，
        // 下游 bearStrike/roadmap 退出逻辑对批量文件失效
        double roadmapStage = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;
        // 艾古形态三件套（基座/阴出/阳现）— 供形态还原门控用；缺失按 0（无基座）处理
        double aiguBase = factors.has(Factor.AIGU_BASE) ? factors.get(Factor.AIGU_BASE) : 0;
        double aiguBear = factors.has(Factor.AIGU_BEAR) ? factors.get(Factor.AIGU_BEAR) : 0;
        double aiguStrike = factors.has(Factor.AIGU_STRIKE) ? factors.get(Factor.AIGU_STRIKE) : 0;
        double aiguPullback = factors.has(Factor.AIGU_PULLBACK) ? factors.get(Factor.AIGU_PULLBACK) : 0;

        double fundamentalScore = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
            Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
        double techScore       = factors.get(Factor.MOMENTUM);
        // 时效性数据源因子已移除（SENTIMENT/FLOW），评分维度中性化
        double sentimentScore  = 50;
        double flowScore       = 50;

        double valuationScore = cheapness(factors);

        return new StockScore(
            stock.code(), stock.name(), industry,
            round(techScore), round(fundamentalScore), round(sentimentScore), round(flowScore),
            round(valueScore), round(momentumScore), round(garpScore), round(aiguScore), round(valuationScore),
            round(roadmapStage), round(bearStrike), round(counterStrike), round(consolZone),
            round(aiguBase), round(aiguBear), round(aiguStrike), round(aiguPullback));
    }

    /**
     * 因子加载：优先复用当日已完成的预计算因子（同输入同公式，结果等价且免重复计算），
     * 当日无预计算记录时回退实时计算。
     */
    private StockFactors loadFactors(StockIdentity stock, LocalDate asOf) {
        var cached = precomputedStore.getFactors(stock.code(), asOf);
        if (!cached.isEmpty()) {
            var m = new EnumMap<Factor, Double>(Factor.class);
            for (var e : cached.entrySet()) {
                try { m.put(Factor.valueOf(e.getKey()), e.getValue()); }
                catch (IllegalArgumentException ignored) {}
            }
            return new StockFactors(m);
        }
        return factorEngine.compute(stock, asOf);
    }

    /** 有效因子均值 — 只计有真实值的因子（与 cheapness 同口径；旧实现把缺失的 50 当真值平均）。 */
    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        int n = 0;
        for (var x : fs) {
            if (f.has(x)) { s += f.get(x); n++; }
        }
        return n == 0 ? 50 : s / n;
    }

    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
    }

    private static double round(double v) {
        return new BigDecimal(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
