package com.jujin.agent.local.market.store;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.local.storage.db.NewsCache;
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
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var lines = newsCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            // 新鲜度修复：时间戳用数据自身的最新日期（≤ref），而非读取时刻 —
            // 旧实现 Instant.now() 使缓存恒"新鲜"，NEWS_CYCLE(7d) 档位形同虚设。
            var ts = newsCache.latestDate(session.code())
                .filter(d -> !d.isAfter(ref))
                .map(NewsTopicCache::atDay)
                .orElseGet(Instant::now);
            return List.of(new DataItem(DataCategory.NEWS,
                "news", "local-news", 7,
                ts, session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("NewsCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    private static Instant atDay(LocalDate d) {
        return d.atStartOfDay(MarketTime.CN_ZONE).toInstant();
    }
}
