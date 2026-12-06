package com.jujin.agent.cloud;

import com.jujin.agent.market.client.FundamentalsClient;
import com.jujin.agent.market.service.FundamentalsRefreshPort;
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
 * Cloud 财报按需刷新：只在该股财报记录不足时拉取，成功写 PostgreSQL。
 *
 * <p>与 local 的 `FundamentalsRefreshService` 同一语义；网络不可达时静默跳过，
 * 不阻断因子/诊断读取已有数据。
 */
public final class CloudFundamentalsRefresh implements FundamentalsRefreshPort {

    private static final Logger LOG = LoggerFactory.getLogger(CloudFundamentalsRefresh.class);
    private static final int MIN_RECORDS = 12;
    private static final long COOLDOWN_MS = 3_600_000L;

    private final FundamentalsClient client;
    private final FundamentalStorePort store;
    private final ConcurrentHashMap<String, Long> lastRefresh = new ConcurrentHashMap<>();

    @Inject
    public CloudFundamentalsRefresh(FundamentalsClient client, FundamentalStorePort store) {
        this.client = client;
        this.store = store;
    }

    @Override
    public int refreshAll(Collection<String> codes) {
        if (codes == null || codes.isEmpty()) return 0;
        int ok = 0;
        for (String code : codes) {
            if (refreshForced(code)) ok++;
        }
        return ok;
    }

    @Override
    public void ensureFresh(String code) {
        if (code == null || code.isBlank()) return;
        try {
            if (store.queryHistory(code, LocalDate.now(), 0, 64).size() >= MIN_RECORDS) {
                return;
            }
        } catch (RuntimeException e) {
            return;
        }
        long now = System.currentTimeMillis();
        var previous = lastRefresh.get(code);
        if (previous != null && now - previous < COOLDOWN_MS) return;
        lastRefresh.put(code, now);
        refreshForced(code);
    }

    /** 显式刷新不检查已有记录/冷却，直接拉取并写入；返回是否拿到数据。 */
    private boolean refreshForced(String code) {
        try {
            var rows = client.fetch(StockIdentity.of(code, Market.CN));
            if (rows != null && !rows.isEmpty()) {
                store.append(code, rows);
                lastRefresh.put(code, System.currentTimeMillis());
                LOG.info("[cloud] 财报刷新 {} 条", rows.size());
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.debug("[cloud] 财报刷新 {} 失败: {}", code, e.getMessage());
        }
        return false;
    }
}
