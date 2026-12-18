package com.jujin.agent.assess.node;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.render.DiagnosisPrompts;

import com.jujin.agent.assess.store.DiagnosisMemory;
import com.jujin.agent.assess.store.DiagnosisMemories;

import com.jujin.agent.llm.LlmClient;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * 诊断记忆反思引擎 — 负责 resolve pending entries、生成 LLM reflection。
 *
 * <p>从 {@link AnalyseGraph} 提取，职责单一：
 * <ul>
 *   <li>根据决策日和当前价格计算收益</li>
 *   <li>生成 LLM 反思（对比 alpha、分析判断对错）</li>
 *   <li>持久化到 {@link DiagnosisMemory}</li>
 * </ul>
 */
public final class ReflectionEngine {

    private static final Logger LOG = LoggerFactory.getLogger(ReflectionEngine.class);

    private final LlmClient fastLlm;
    private final DiagnosisMemories memories;
    private final KlineReadPort klineRepo;

    @Inject
    public ReflectionEngine(@Inject("fast") LlmClient fastLlm,
                            DiagnosisMemories memories,
                            KlineReadPort klineRepo) {
        this.fastLlm = fastLlm;
        this.memories = memories;
        this.klineRepo = klineRepo;
    }

    // ── Public API ────────────────────────────────────────

    /**
     * Resolve a pending decision: fetch current price vs decision-date price,
     * compute raw + alpha returns, generate LLM reflection, store in memories.
     */
    public void resolvePending(String accountId, String code, Market market,
                               DiagnosisMemory.PastEntry pending) {
        resolvePending(accountId, code, market, pending, pending.investStyle());
    }

    /** Resolve pending with explicit investStyle. */
    public void resolvePending(String accountId, String code, Market market,
                               DiagnosisMemory.PastEntry pending, String investStyle) {
        LocalDate decisionDate = LocalDate.parse(pending.date());
        final BigDecimal priceNow = fetchCurrentPrice(code, market);
        final BigDecimal priceThen = fetchPriceAtDate(code, market, decisionDate);
        if (priceNow == null || priceThen == null || priceThen.signum() == 0) return;

        double rawReturn = priceNow.subtract(priceThen)
            .divide(priceThen, 4, RoundingMode.HALF_UP).doubleValue();
        double alphaReturn = rawReturn - fetchBenchmarkReturn(market, decisionDate);
        int holdingDays = (int) ChronoUnit.DAYS.between(decisionDate, MarketTime.today());

        String style = investStyle != null ? investStyle : pending.investStyle();
        try {
            var mem = accountId == null ? null : memories.forAccount(accountId);
            String reflection;
            String llmAccount = com.jujin.agent.assess.engine.DiagnosisEngine.REPLAY_ACCOUNT
                .equals(accountId) ? null : accountId;
            try (var llmScope = com.jujin.agent.runtime.identity.LlmAccountContext.open(llmAccount)) {
                reflection = generateReflection(pending, rawReturn, alphaReturn, holdingDays,
                    mem != null ? mem.getLastReflection(code, style) : null, style);
            }
            if (mem != null) {
                mem.resolve(code, style,
                    new DiagnosisMemory.Outcome(rawReturn, alphaReturn, holdingDays, reflection));
            }
            LOG.info("Reflection resolved for {}: raw={:+.1%}", code, rawReturn * 100);
        } catch (Exception e) {
            LOG.warn("Reflection generation failed for {}: {}", code, e.getMessage());
        }
    }

    /** Resolve all pending memories entries. */
    public void resolveAllPending() {
        int count = 0;
        // 记忆按账户落盘 → 逐个账户跑。目录即事实（DiagnosisMemories.accounts()）。
        for (String accountId : memories.accounts()) {
            for (var entry : memories.forAccount(accountId).listEntries()) {
                if (!entry.pending()) continue;
                try {
                    Market market = entry.market() != null
                        ? Market.valueOf(entry.market()) : Market.CN;
                    resolvePending(accountId, entry.ticker(), market, entry, entry.investStyle());
                    count++;
                } catch (Exception e) {
                    LOG.warn("Auto-reflect failed for {}/{}: {}", accountId, entry.ticker(), e.getMessage());
                }
            }
        }
        if (count > 0) LOG.info("Auto-reflect resolved {} pending entries", count);
    }

    // ── Private helpers ───────────────────────────────────

    private BigDecimal fetchCurrentPrice(String code, Market market) {
        try {
            var bars = klineRepo.query(code, market,
                MarketTime.today().minusDays(5), MarketTime.today());
            return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
        } catch (Exception e) { return null; }
    }

    private BigDecimal fetchPriceAtDate(String code, Market market, LocalDate date) {
        try {
            var bars = klineRepo.query(code, market, date.minusDays(5), date.plusDays(1));
            return !bars.isEmpty() ? bars.get(bars.size() - 1).close() : null;
        } catch (Exception e) { return null; }
    }

    private BigDecimal indexCloseAt(String code, Market market, LocalDate from, LocalDate to) {
        try {
            var bars = klineRepo.queryIndex(code, market, KlinePeriod.DAILY, from, to);
            return bars.isEmpty() ? null : bars.get(bars.size() - 1).close();
        } catch (Exception e) { return null; }
    }

    private double fetchBenchmarkReturn(Market market, LocalDate fromDate) {
        String benchCode = switch (market) {
            case US -> "SPY";
            case CN -> "000300";
            case HK -> "HSI";
        };
        try {
            // 指数 K 线存于 index/ 子目录 — 旧实现按个股路径读，恒 null，
            // alpha 静默退化成原始收益。
            BigDecimal thenPrice = indexCloseAt(benchCode, market,
                fromDate.minusDays(5), fromDate.plusDays(1));
            BigDecimal nowPrice = indexCloseAt(benchCode, market,
                MarketTime.today().minusDays(5), MarketTime.today());
            if (thenPrice == null || nowPrice == null || thenPrice.signum() == 0) return 0;
            return nowPrice.subtract(thenPrice).divide(thenPrice, 4, RoundingMode.HALF_UP).doubleValue();
        } catch (Exception e) {
            LOG.debug("Benchmark unavailable for {}: {}", market, e.getMessage());
            return 0;
        }
    }

    private String generateReflection(DiagnosisMemory.PastEntry e,
                                       double raw, double alpha, int days,
                                       String prevReflection, String investStyle) {
    return DiagnosisPrompts.generateReflection(fastLlm,
            e.ticker(), e.decision(), e.confidence(),
            raw, alpha, days,
            e.reasoning(), e.reportsJson(),
            prevReflection, investStyle);
    }
}
