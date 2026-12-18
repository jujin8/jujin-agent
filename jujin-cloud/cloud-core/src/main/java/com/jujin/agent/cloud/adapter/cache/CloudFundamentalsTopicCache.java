package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/** 财报持久缓存：active PostgreSQL {@code cloud_fin_data}。 */
public final class CloudFundamentalsTopicCache implements TopicCache {

    private final FundamentalPort fundamentals;

    @Inject
    public CloudFundamentalsTopicCache(FundamentalPort fundamentals) {
        this.fundamentals = fundamentals;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.FINANCIALS);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var lines = fundamentals.queryHistory(session.code(), ref, 0, 8);
            if (lines.isEmpty()) return List.of();
            return List.of(new DataItem(DataCategory.FUNDAMENTALS,
                "financials", "cloud-fin-data", 8,
                timestamp(lines), session.code(), String.join("\n", lines)));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static Instant timestamp(List<String> lines) {
        for (String line : lines) {
            var ts = date(line, "announceDate");
            if (ts == null) ts = date(line, "reportDate");
            if (ts != null) return ts;
        }
        return Instant.now();
    }

    private static Instant date(String line, String key) {
        int at = line.indexOf("\"" + key + "\":\"");
        if (at < 0) return null;
        int start = at + key.length() + 4;
        if (start + 10 > line.length()) return null;
        try {
            return LocalDate.parse(line.substring(start, start + 10))
                .atStartOfDay(MarketTime.CN_ZONE).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
