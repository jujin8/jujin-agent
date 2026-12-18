package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.cloud.adapter.market.CloudStockClassification;


import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.port.ValuationPort;
import com.jujin.agent.storage.port.ValuationRecord;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/** 行业/概念 + 最新估值：供诊断 INDUSTRY topic 使用。 */
public final class CloudIndustryTopicCache implements TopicCache {

    private final CloudStockClassification classification;
    private final ValuationPort valuations;

    @Inject
    public CloudIndustryTopicCache(CloudStockClassification classification,
                                   ValuationPort valuations) {
        this.classification = classification;
        this.valuations = valuations;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.INDUSTRY);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var ref = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var profile = classification.profile(session.code()).orElse(null);
            var records = valuations.query(session.code(), ref);
            ValuationRecord latest = records.isEmpty() ? null : records.getLast();
            if (profile == null && latest == null) return List.of();

            var sb = new StringBuilder();
            LocalDate date = ref;
            if (profile != null) {
                sb.append("行业: ").append(profile.industry().isBlank() ? "未知" : profile.industry());
                sb.append("\n概念: ").append(profile.concepts().isEmpty()
                    ? "无" : String.join("、", profile.concepts()));
            }
            if (latest != null) {
                if (!sb.isEmpty()) sb.append('\n');
                sb.append("估值(").append(latest.date()).append("):")
                    .append(" PE(TTM)=").append(num(latest.peTtm()))
                    .append(" PB=").append(num(latest.pbMrq()))
                    .append(" PS(TTM)=").append(num(latest.psTtm()))
                    .append(" 总市值(亿)=").append(num(latest.totalMcap()));
                date = latest.date();
            }
            return List.of(new DataItem(DataCategory.CONTEXT,
                "industry", "cloud-industry", 7,
                date.atStartOfDay(MarketTime.CN_ZONE).toInstant(),
                session.code(), sb.toString()));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String num(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }
}
