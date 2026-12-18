package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.port.AnnouncementPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/** 公告持久缓存：active PostgreSQL {@code cloud_announcements}，供 POLICY topic 使用。 */
public final class CloudAnnouncementTopicCache implements TopicCache {

    private static final int LOOKBACK_DAYS = 90;

    private final AnnouncementPort announcements;

    @Inject
    public CloudAnnouncementTopicCache(AnnouncementPort announcements) {
        this.announcements = announcements;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.POLICY);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var items = announcements.recent(session.code(), ref.minusDays(LOOKBACK_DAYS), ref);
            if (items.isEmpty()) return List.of();
            var sb = new StringBuilder();
            LocalDate latest = null;
            for (var item : items) {
                sb.append(item.date()).append(" [").append(item.type()).append("] ")
                    .append(item.title()).append('\n');
                if (latest == null || item.date().isAfter(latest)) latest = item.date();
            }
            return List.of(new DataItem(DataCategory.POLICY,
                "policy", "cloud-announcements", 8,
                at(latest), session.code(), sb.toString()));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static Instant at(LocalDate date) {
        return date == null ? Instant.now()
            : date.atStartOfDay(MarketTime.CN_ZONE).toInstant();
    }
}
