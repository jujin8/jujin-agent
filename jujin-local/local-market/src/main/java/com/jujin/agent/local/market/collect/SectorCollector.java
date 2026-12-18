package com.jujin.agent.local.market.collect;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.collect.SectorBoardCollector;
import com.jujin.agent.local.storage.db.SectorCache;
import com.jujin.agent.storage.port.SectorWritePort;

import com.jujin.agent.local.market.derive.SectorDerivedService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * Collects daily sector/industry performance snapshots for trend analysis.
 *
 * <p>Uses {@link MarketDataFeed} for industry data acquisition — same multi-source,
 * health-aware routing as all other data topics. Concept block rankings
 * fetched directly (market-wide data, not per-stock).
 */
public final class SectorCollector {

    private static final Logger LOG = LoggerFactory.getLogger(SectorCollector.class);

    private final SectorWritePort cache;
    private final com.jujin.agent.market.client.EastMoneyRateLimiter eastmoney;
    private final SectorDerivedService derivedService;
    private final SectorBoardCollector board;
    private final SectorCircuitBreaker circuit = new SectorCircuitBreaker();

    public SectorCollector(SectorCache cache,
                           com.jujin.agent.market.client.EastMoneyRateLimiter eastmoney,
                           SectorDerivedService derivedService) {
        this((SectorWritePort) cache, eastmoney, derivedService);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCollector(SectorWritePort cache,
                           com.jujin.agent.market.client.EastMoneyRateLimiter eastmoney,
                           SectorDerivedService derivedService) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.eastmoney = Objects.requireNonNull(eastmoney, "eastmoney");
        this.derivedService = Objects.requireNonNull(derivedService, "derivedService");
        this.board = new SectorBoardCollector(eastmoney, cache);
    }

    /** Collect today's sector data from all available sources. */
    public int collectAll() {
        LocalDate today = MarketTime.today();
        // 熔断只阻止“下一次运行”继续探测；同一次运行仍把行业和概念各试一遍，
        // 避免行业失败时误伤本来可能成功的概念接口。
        boolean circuitOpen = circuit.isOpen();
        if (circuitOpen) {
            LOG.warn("SectorCollector: EastMoney circuit open ({}), skip clist probes",
                circuit.lastFailure());
        }

        int industry = circuitOpen ? 0 : collectIndustry(today);
        int concepts = circuitOpen ? 0 : collectConcepts(today);
        int total = industry + concepts;

        // 东财任一类型没有拿到数据时，用本地 K 线 + 板块映射派生一份。
        // 不能只打日志返回 0：下游的板块加速/趋势会继续读旧快照，看起来像“有数据”。
        if (industry == 0 || concepts == 0) {
            try {
                int derived = derivedService.deriveAndStore();
                if (derived > 0) {
                    LOG.warn("SectorCollector: EastMoney unavailable/partial, stored {} derived sector entries",
                        derived);
                    total += derived;
                } else {
                    LOG.warn("SectorCollector: derived sector fallback produced 0 entries");
                }
            } catch (RuntimeException e) {
                LOG.warn("SectorCollector: derived sector fallback failed: {}", e.getMessage());
            }
        }

        LOG.info("SectorCollector: collected {} sector entries total (industry={}, concepts={})",
            total, industry, concepts);
        return total;
    }

    /** Collect industry ranking via shared engine collector. */
    private int collectIndustry(LocalDate today) {
        try {
            int n = fetchWithRetry(() -> board.collectIndustry(today, 200), "eastmoney industry");
            if (n > 0) {
                circuit.recordSuccess();
                LOG.info("SectorCollector: {} eastmoney industry sectors", n);
                return n;
            }
            circuit.recordFailure("industry ranking returned empty");
            LOG.warn("SectorCollector: eastmoney industry returned empty; circuit opens for {}",
                SectorCircuitBreaker.DEFAULT_COOLDOWN);
        } catch (Exception e) {
            circuit.recordFailure(e.getMessage());
            LOG.warn("SectorCollector: eastmoney industry failed after retries: {}; circuit opens for {}",
                e.getMessage(), SectorCircuitBreaker.DEFAULT_COOLDOWN);
        }
        return 0;
    }

    /** Collect concept block ranking via shared engine collector. */
    private int collectConcepts(LocalDate today) {
        try {
            int n = fetchWithRetry(() -> board.collectConcepts(today, 30), "eastmoney concepts");
            if (n > 0) {
                circuit.recordSuccess();
                LOG.info("SectorCollector: {} eastmoney concept sectors", n);
                return n;
            }
            circuit.recordFailure("concept ranking returned empty");
            LOG.warn("SectorCollector: eastmoney concepts returned empty; circuit opens for {}",
                SectorCircuitBreaker.DEFAULT_COOLDOWN);
        } catch (Exception e) {
            circuit.recordFailure(e.getMessage());
            LOG.warn("SectorCollector: eastmoney concepts failed after retries: {}; circuit opens for {}",
                e.getMessage(), SectorCircuitBreaker.DEFAULT_COOLDOWN);
        }
        return 0;
    }

    private static <T> T fetchWithRetry(java.util.concurrent.Callable<T> callable, String label) throws Exception {
        Exception last = null;
        for (int i = 0; i < 3; i++) {
            try {
                T result = callable.call();
                if (result instanceof List && ((List<?>)result).isEmpty()) {
                    if (i < 2) { Thread.sleep(1000); continue; }
                }
                return result;
            } catch (Exception e) {
                last = e;
                LOG.warn("SectorCollector: {} attempt {}/3 failed: {}", label, i + 1, e.getMessage());
                if (i < 2) Thread.sleep(1000);
            }
        }
        throw last;
    }

}
