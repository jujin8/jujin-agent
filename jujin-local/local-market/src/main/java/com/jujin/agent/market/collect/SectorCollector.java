package com.jujin.agent.market.collect;

import com.jujin.agent.storage.db.SectorCache;
import com.jujin.agent.storage.port.SectorWritePort;

import com.jujin.agent.market.service.DataFeed;
import com.jujin.agent.market.derive.SectorDerivedService;
import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.market.client.SignalDataClient;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Collects daily sector/industry performance snapshots for trend analysis.
 *
 * <p>Uses {@link DataFeed} for industry data acquisition — same multi-source,
 * health-aware routing as all other data topics. Concept block rankings
 * fetched directly (market-wide data, not per-stock).
 */
public final class SectorCollector {

    private static final Logger LOG = LoggerFactory.getLogger(SectorCollector.class);

    private final SectorWritePort cache;
    private final DataFeed dataFeed;
    private final SignalDataClient signalClient;
    private final com.jujin.agent.market.client.EastMoneyRateLimiter eastmoney;
    private final SectorDerivedService derivedService;
    private final SectorCircuitBreaker circuit = new SectorCircuitBreaker();

    public SectorCollector(SectorCache cache, DataFeed dataFeed, SignalDataClient signalClient,
                           com.jujin.agent.market.client.EastMoneyRateLimiter eastmoney,
                           SectorDerivedService derivedService) {
        this((SectorWritePort) cache, dataFeed, signalClient, eastmoney, derivedService);
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public SectorCollector(SectorWritePort cache, DataFeed dataFeed, SignalDataClient signalClient,
                           com.jujin.agent.market.client.EastMoneyRateLimiter eastmoney,
                           SectorDerivedService derivedService) {
        this.cache = Objects.requireNonNull(cache, "cache");
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.signalClient = Objects.requireNonNull(signalClient, "signalClient");
        this.eastmoney = Objects.requireNonNull(eastmoney, "eastmoney");
        this.derivedService = Objects.requireNonNull(derivedService, "derivedService");
    }

    /** Collect today's sector data from all available sources. */
    public int collectAll() {
        LocalDate today = LocalDate.now();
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

    /** Collect industry ranking via DataFeed + fallback. */
    private int collectIndustry(LocalDate today) {
        try {
            var ranks = fetchWithRetry(() -> signalClient.fetchIndustryRanking(), "eastmoney industry");
            if (!ranks.isEmpty()) {
                circuit.recordSuccess();
                var entries = ranks.stream()
                    .map(r -> new SectorEntry(
                        r.name(), r.changePct() != null ? r.changePct().doubleValue() : 0.0,
                        r.stockCount(), r.leadingStock()))
                    .toList();
                cache.append("eastmoney", "industry", today, entries);
                LOG.info("SectorCollector: {} eastmoney industry sectors", entries.size());
                return entries.size();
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

    /** Collect concept block ranking. */
    private int collectConcepts(LocalDate today) {
        try {
            var concepts = fetchWithRetry(() -> fetchHotConcepts(), "eastmoney concepts");
            if (!concepts.isEmpty()) {
                circuit.recordSuccess();
                cache.append("eastmoney", "concept", today, concepts);
                LOG.info("SectorCollector: {} eastmoney concept sectors", concepts.size());
                return concepts.size();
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

    private List<SectorEntry> fetchHotConcepts() throws IOException {
        // 旧实现裸 HttpURLConnection — 绕开统一限流/连接池（"所有 eastmoney.com
        // 接口都应通过限流器"是本类文档自己的约定）。
        String url = "https://push2.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=30&po=1&np=1&fltt=2&invt=2&fid=f3"
            + "&fs=m:90+t:3&fields=f3,f12,f14,f104,f105,f106,f128";
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
            .timeout(java.time.Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/")
            .GET().build();
        try {
            var resp = eastmoney.send(request);
            if (resp.statusCode() != 200) return List.of();
            return parseConceptList(JsonUtils.parseObject(resp.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted fetching hot concepts", e);
        }
    }

    static List<SectorEntry> parseConceptList(JsonObject root) {
        if (root == null) return List.of();
        var data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        var arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        var list = new ArrayList<SectorEntry>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            Double f3 = item.getDouble("f3");
            list.add(new SectorEntry(
                item.getString("f14"), f3 != null ? f3 : 0.0,
                // 家数 = 上涨 + 下跌 + 平盘；f124 是更新时间，不是家数
                SignalDataClient.boardStockCount(item),
                item.getString("f128")));
        }
        return list;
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
