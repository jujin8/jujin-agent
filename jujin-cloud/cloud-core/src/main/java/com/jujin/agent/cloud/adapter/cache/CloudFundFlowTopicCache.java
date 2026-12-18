package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.port.FundFlowPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/** 资金流持久缓存：active PostgreSQL {@code cloud_fundflow} 的上游文本。 */
public final class CloudFundFlowTopicCache implements TopicCache {

    private final FundFlowPort flows;

    @Inject
    public CloudFundFlowTopicCache(FundFlowPort flows) {
        this.flows = flows;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.FUND_FLOW);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var lines = flows.queryAll(session.code());
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            LocalDate latest = null;
            for (DatedLine line : lines) {
                if (line.date().isAfter(ref)) continue;
                sb.append(line.date()).append(' ').append(line.content()).append('\n');
                if (latest == null || line.date().isAfter(latest)) latest = line.date();
            }
            if (sb.isEmpty()) return List.of();
            return List.of(new DataItem(DataCategory.FLOW,
                "fund-flow", "cloud-fundflow", 7,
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
