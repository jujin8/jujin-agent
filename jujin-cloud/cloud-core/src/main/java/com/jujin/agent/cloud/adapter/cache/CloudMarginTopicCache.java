package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.port.MarginPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** 两融持久缓存：active PostgreSQL {@code cloud_margin} 的格式化文本。 */
public final class CloudMarginTopicCache implements TopicCache {

    private final MarginPort margins;

    @Inject
    public CloudMarginTopicCache(MarginPort margins) {
        this.margins = margins;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.MARGIN);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var texts = margins.queryText(session.code(), ref);
            if (texts.isEmpty()) return List.of();
            var latest = margins.query(session.code(), ref).stream()
                .map(record -> record.date())
                .max(Comparator.naturalOrder())
                .orElse(ref);
            return List.of(new DataItem(DataCategory.FLOW,
                "margin", "cloud-margin", 7,
                latest.atStartOfDay(MarketTime.CN_ZONE).toInstant(),
                session.code(), texts.getLast()));
        } catch (RuntimeException e) {
            return List.of();
        }
    }
}
