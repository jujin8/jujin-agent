package com.jujin.agent.data.store;

import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** 基本面持久缓存（H2 fin_data 表）。 */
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
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var content = finDataStore.query(session.code(), ref);
            if (content.isBlank()) return List.of();
            return List.of(new DataItem(DataCategory.FUNDAMENTALS,
                "financials", "local-fundamentals", 8,
                Instant.now(), session.code(), content));
        } catch (Exception e) {
            LOG.debug("FinDataStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }
}
