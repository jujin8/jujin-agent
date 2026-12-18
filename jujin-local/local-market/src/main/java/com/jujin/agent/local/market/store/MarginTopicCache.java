package com.jujin.agent.local.market.store;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.local.market.collect.MarginCache;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/** 两融持久缓存读取侧（结构化数字已由 {@link MarginCache} 持有，这里出 LLM 文本）。 */
public final class MarginTopicCache implements TopicCache {

    private final MarginCache marginCache;

    @Inject
    public MarginTopicCache(MarginCache marginCache) {
        this.marginCache = marginCache;
    }

    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.MARGIN); }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            LocalDate ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var texts = marginCache.queryText(session.code(), ref);
            if (texts.isEmpty()) return List.of();
            return List.of(new DataItem(DataCategory.FLOW, "margin", "local-margin", 7,
                ref.atStartOfDay(MarketTime.CN_ZONE).toInstant(),
                session.code(), texts.get(texts.size() - 1)));
        } catch (Exception e) {
            return List.of();
        }
    }
}
