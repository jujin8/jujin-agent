package com.jujin.agent.market.service;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.client.FundamentalsClient;
import com.jujin.agent.market.port.FundamentalsRefreshPort;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.storage.port.FundamentalStorePort;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 财报按需刷新（engine 共享实现）：记录不足时拉取，成功写宿主提供的
 * {@link FundamentalStorePort}。网络不可达时静默跳过，不阻断已有数据读取。
 */
public final class FundamentalsRefresher implements FundamentalsRefreshPort {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsRefresher.class);
    private static final int MIN_RECORDS = 12;
    private static final long COOLDOWN_MS = 3_600_000L;

    private final FundamentalsClient client;
    private final FundamentalStorePort store;
    private final ConcurrentHashMap<String, Long> lastRefresh = new ConcurrentHashMap<>();

    @Inject
    public FundamentalsRefresher(FundamentalsClient client, FundamentalStorePort store) {
        this.client = client;
        this.store = store;
    }

    public enum Outcome { WRITTEN, EMPTY, FAILED }

    @Override
    public int refreshAll(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return 0;
        int ok = 0;
        for (String code : codes) {
            if (refresh(code) == Outcome.WRITTEN) ok++;
        }
        return ok;
    }

    /** 强制刷新单只；供宿主批量回填统计空/失败。 */
    public Outcome refresh(String code) {
        return fetchAndStore(code);
    }

    @Override
    public void ensureFresh(String code) {
        if (code == null || code.isBlank()) return;
        try {
            if (store.queryHistory(code, MarketTime.today(), 0, 64).size() >= MIN_RECORDS) {
                return;
            }
        } catch (RuntimeException e) {
            return;
        }
        long now = System.currentTimeMillis();
        var previous = lastRefresh.get(code);
        if (previous != null && now - previous < COOLDOWN_MS) return;
        lastRefresh.put(code, now);
        fetchAndStore(code);
    }

    /** 显式刷新不检查已有记录/冷却，直接拉取并写入。 */
    private Outcome fetchAndStore(String code) {
        try {
            var rows = client.fetch(StockIdentity.of(code, Market.CN));
            if (rows != null && !rows.isEmpty()) {
                store.append(code, rows);
                lastRefresh.put(code, System.currentTimeMillis());
                LOG.info("[fundamentals] 刷新 {} 条", rows.size());
                return Outcome.WRITTEN;
            }
            return Outcome.EMPTY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.FAILED;
        } catch (Exception e) {
            LOG.debug("[fundamentals] 刷新 {} 失败: {}", code, e.getMessage());
            return Outcome.FAILED;
        }
    }
}
