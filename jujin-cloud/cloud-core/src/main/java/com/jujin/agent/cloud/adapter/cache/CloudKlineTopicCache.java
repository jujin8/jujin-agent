package com.jujin.agent.cloud.adapter.cache;

import com.jujin.agent.storage.MarketTime;


import com.jujin.agent.market.spi.DataSpec;
import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.config.TradingCalendar;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * K 线持久缓存：active PostgreSQL bars。
 *
 * <p>与 local 的 {@code KlineTopicCache} 同语义：日/周/月三个 topic；
 * 回测模式只要求覆盖到 asOfDate，不触发 live fetch；实时模式按最后一条 bar 的日期判断陈旧。
 */
public final class CloudKlineTopicCache implements TopicCache {

    private static final Duration DAILY_STALE = Duration.ofDays(3);
    private static final Duration WEEKLY_STALE = Duration.ofDays(10);
    private static final Duration MONTHLY_STALE = Duration.ofDays(45);

    private final KlineReadPort klines;

    @Inject
    public CloudKlineTopicCache(KlineReadPort klines) {
        this.klines = klines;
    }

    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var period = period(topic);
            int days = topic == DataTopic.KLINE_WEEKLY ? 500
                : topic == DataTopic.KLINE_MONTHLY ? 2000 : 250;
            var rawRef = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var ref = TradingCalendar.adjustToLastTradingDay(rawRef, session.market());
            var bars = klines.query(session.code(), session.market(), period,
                ref.minusDays(days), ref);
            if (bars.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var bar : bars) {
                sb.append(bar.date()).append(" O:").append(bar.open())
                    .append(" H:").append(bar.high()).append(" L:").append(bar.low())
                    .append(" C:").append(bar.close()).append(" V:").append(bar.volume())
                    .append('\n');
            }
            var last = bars.getLast().date();
            return List.of(new DataItem(DataCategory.MARKET,
                topic.name().toLowerCase(), "cloud-kline", 8,
                last.atStartOfDay(MarketTime.CN_ZONE).toInstant(),
                session.code(), sb.toString()));
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    @Override
    public boolean isFresh(DataSession session, DataSpec spec, List<DataItem> local) {
        if (local.isEmpty()) return false;
        var latest = klines.latestDate(session.code(), session.market(), period(spec.topic()));
        if (latest.isEmpty()) return false;
        if (session.asOfDate() != null) {
            return !latest.get().isBefore(session.asOfDate());
        }
        var limit = switch (spec.topic()) {
            case KLINE_WEEKLY -> WEEKLY_STALE;
            case KLINE_MONTHLY -> MONTHLY_STALE;
            default -> DAILY_STALE;
        };
        return Duration.between(latest.get().atStartOfDay(), MarketTime.today().atStartOfDay())
            .compareTo(limit) <= 0;
    }

    private static KlinePeriod period(DataTopic topic) {
        return switch (topic) {
            case KLINE_WEEKLY -> KlinePeriod.WEEKLY;
            case KLINE_MONTHLY -> KlinePeriod.MONTHLY;
            default -> KlinePeriod.DAILY;
        };
    }
}
