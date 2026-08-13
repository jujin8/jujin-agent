package com.jujin.agent.data.store;

import com.jujin.agent.data.db.NewsCache;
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

/** 新闻持久缓存（JSONL）。 */
public final class NewsTopicCache implements TopicCache {

    private static final Logger LOG = LoggerFactory.getLogger(NewsTopicCache.class);

    private final NewsCache newsCache;

    @Inject
    public NewsTopicCache(NewsCache newsCache) {
        this.newsCache = newsCache;
    }

    @Override
    public Set<DataTopic> topics() {
        return Set.of(DataTopic.NEWS);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var lines = newsCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            return List.of(new DataItem(DataCategory.NEWS,
                "news", "local-news", 7,
                Instant.now(), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("NewsCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }
}
