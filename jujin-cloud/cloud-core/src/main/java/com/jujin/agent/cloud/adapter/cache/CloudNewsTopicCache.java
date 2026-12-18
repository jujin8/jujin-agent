package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.port.NewsPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/** 新闻持久缓存：active PostgreSQL {@code cloud_news}。 */
public final class CloudNewsTopicCache implements TopicCache {

    private final NewsPort news;

    @Inject
    public CloudNewsTopicCache(NewsPort news) {
        this.news = news;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.NEWS);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var lines = news.queryAll(session.code());
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            LocalDate latest = null;
            for (DatedLine line : lines) {
                if (line.date().isAfter(ref)) continue;
                sb.append(line.date()).append(' ').append(line.content()).append('\n');
                if (latest == null || line.date().isAfter(latest)) latest = line.date();
            }
            if (sb.isEmpty()) return List.of();
            return List.of(new DataItem(DataCategory.NEWS,
                "news", "cloud-news", 7,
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
