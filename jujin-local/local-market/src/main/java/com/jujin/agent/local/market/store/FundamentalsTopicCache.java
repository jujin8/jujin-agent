package com.jujin.agent.local.market.store;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.local.storage.db.FinDataStore;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** 基本面持久缓存（SQLite fundamental.db 的 fin_data 表）。 */
public final class FundamentalsTopicCache implements TopicCache {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsTopicCache.class);

    private final FinDataStore finDataStore;

    @Inject
    public FundamentalsTopicCache(FinDataStore finDataStore) {
        this.finDataStore = finDataStore;
    }

    @Override
    public Set<DataTopic> topics() {
        return Set.of(DataTopic.FINANCIALS);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var content = finDataStore.query(session.code(), ref);
            if (content.isBlank()) return List.of();
            // 新鲜度修复：时间戳用最新财报日期（≤ref），而非读取时刻 —
            // 旧实现 Instant.now() 使基本面缓存恒"新鲜"，FUNDAMENTAL(30d) 档位形同虚设。
            var ts = finDataStore.latestDate(session.code(), ref)
                .map(FundamentalsTopicCache::atDay)
                .orElseGet(Instant::now);
            return List.of(new DataItem(DataCategory.FUNDAMENTALS,
                "financials", "local-fundamentals", 8,
                ts, session.code(), content));
        } catch (Exception e) {
            LOG.debug("FinDataStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private static Instant atDay(LocalDate d) {
        return d.atStartOfDay(MarketTime.CN_ZONE).toInstant();
    }
}
