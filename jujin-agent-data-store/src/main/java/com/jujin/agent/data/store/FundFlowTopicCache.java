package com.jujin.agent.data.store;

import com.jujin.agent.data.db.FundFlowCache;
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

/** 资金流持久缓存（JSONL）。 */
public final class FundFlowTopicCache implements TopicCache {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowTopicCache.class);

    private final FundFlowCache fundFlowCache;

    @Inject
    public FundFlowTopicCache(FundFlowCache fundFlowCache) {
        this.fundFlowCache = fundFlowCache;
    }

    @Override
    public Set<DataTopic> topics() {
        return Set.of(DataTopic.FUND_FLOW);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : LocalDate.now();
            var lines = fundFlowCache.query(session.code(), ref);
            if (lines.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var line : lines) sb.append(line).append("\n");
            return List.of(new DataItem(DataCategory.FLOW,
                "fund-flow", "local-fundflow", 7,
                Instant.now(), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("FundFlowCache load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }
}
