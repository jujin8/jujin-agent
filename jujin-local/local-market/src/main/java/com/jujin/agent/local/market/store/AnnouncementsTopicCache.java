package com.jujin.agent.local.market.store;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.local.storage.db.AnnouncementsCache;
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

/** 巨潮公告持久缓存（JSONL）— POLICY topic 读取侧。 */
public final class AnnouncementsTopicCache implements TopicCache {

    private static final Logger LOG = LoggerFactory.getLogger(AnnouncementsTopicCache.class);

    private final AnnouncementsCache announcementsCache;

    @Inject
    public AnnouncementsTopicCache(AnnouncementsCache announcementsCache) {
        this.announcementsCache = announcementsCache;
    }

    @Override
    public Set<DataTopic> topics() {
        return Set.of(DataTopic.POLICY);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var lines = announcementsCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var content = String.join("\n", lines);
            // 新鲜度：时间戳用公告自身最新日期（≤ref），与 NewsTopicCache 同口径 —
            // 缓存命中判定跟随公告实际更新，而非读取时刻。
            var ts = announcementsCache.latestDate(session.code())
                .filter(d -> !d.isAfter(ref))
                .map(d -> d.atStartOfDay(MarketTime.CN_ZONE).toInstant())
                .orElseGet(Instant::now);
            return List.of(new DataItem(DataCategory.POLICY,
                "policy", "local-announcements", 8,
                ts, session.code(), content));
        } catch (Exception e) {
            LOG.debug("AnnouncementsCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }
}
