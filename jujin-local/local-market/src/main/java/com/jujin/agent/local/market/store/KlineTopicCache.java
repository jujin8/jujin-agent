package com.jujin.agent.local.market.store;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.store.DataSession;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.TradingCalendar;
import com.jujin.agent.local.storage.db.KlineStore;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.DataSpec;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import com.jujin.agent.storage.model.KlinePeriod;

/**
 * K 线持久缓存（二进制文件）— 覆盖日/周/月三个 topic。
 *
 * <p>新鲜度以 store 内最后一条 bar 的日期判定：实时诊断模式对比最近交易日
 * （日 3 天 / 周 10 天 / 月 45 天）；回测模式（asOfDate）只要求覆盖到 asOfDate，
 * 绝不触发 live fetch（防未来数据泄漏）。
 */
public final class KlineTopicCache implements TopicCache {

    private static final Logger LOG = LoggerFactory.getLogger(KlineTopicCache.class);

    private static final Duration DAILY_STALE = Duration.ofDays(3);
    private static final Duration WEEKLY_STALE = Duration.ofDays(10);
    private static final Duration MONTHLY_STALE = Duration.ofDays(45);

    private final KlineReadPort klineStore;

    /** 兼容旧测试/调用方的具体类型构造。 */
    public KlineTopicCache(KlineStore klineStore) {
        this((KlineReadPort) klineStore);
    }

    @Inject
    public KlineTopicCache(KlineReadPort klineStore) {
        this.klineStore = klineStore;
    }

    @Override
    public Set<DataTopic> topics() {
        return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY);
    }

    @Override
    public List<DataItem> load(DataSession session, DataTopic topic) {
        try {
            var period = switch (topic) {
                case KLINE_WEEKLY -> KlinePeriod.WEEKLY;
                case KLINE_MONTHLY -> KlinePeriod.MONTHLY;
                default -> KlinePeriod.DAILY;
            };
            int days = topic == DataTopic.KLINE_WEEKLY ? 500
                : topic == DataTopic.KLINE_MONTHLY ? 2000 : 250;

            // Adjust asOfDate to last trading day (handle weekends/holidays)
            var rawRef = session.asOfDate() != null ? session.asOfDate() : MarketTime.today();
            var ref = TradingCalendar.adjustToLastTradingDay(rawRef, session.market());

            var bars = klineStore.query(session.code(), session.market(), period,
                ref.minusDays(days), ref);
            if (bars.isEmpty()) return List.of();
            var sb = new StringBuilder();
            for (var b : bars)
                sb.append(b.date()).append(" O:").append(b.open())
                  .append(" H:").append(b.high()).append(" L:").append(b.low())
                  .append(" C:").append(b.close()).append(" V:").append(b.volume()).append("\n");
            return List.of(new DataItem(DataCategory.MARKET,
                topic.name().toLowerCase(), "local-kline", 8,
                Instant.now(), session.code(), sb.toString()));
        } catch (Exception e) {
            LOG.debug("KlineStore load failed for {}: {}", session.code(), e.getMessage());
            return List.of();
        }
    }

    @Override
    public boolean isFresh(DataSession session, DataSpec spec, List<DataItem> local) {
        if (local.isEmpty()) return false;
        var topic = spec.topic();
        var period = switch (topic) {
            case KLINE_WEEKLY -> KlinePeriod.WEEKLY;
            case KLINE_MONTHLY -> KlinePeriod.MONTHLY;
            default -> KlinePeriod.DAILY;
        };
        var latest = klineStore.latestDate(session.code(), session.market(), period);
        if (latest.isEmpty()) return false;

        if (session.asOfDate() != null) {
            // 回测模式：只要求覆盖到 asOfDate（从不 live fetch，防未来数据泄漏）
            return !latest.get().isBefore(session.asOfDate());
        }
        var limit = switch (topic) {
            case KLINE_DAILY -> DAILY_STALE;
            case KLINE_WEEKLY -> WEEKLY_STALE;
            default -> MONTHLY_STALE;
        };
        return Duration.between(latest.get().atStartOfDay(), MarketTime.today().atStartOfDay())
            .compareTo(limit) <= 0;
    }
}
