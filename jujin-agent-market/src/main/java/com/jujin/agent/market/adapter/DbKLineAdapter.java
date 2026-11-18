package com.jujin.agent.market.adapter;

import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Fetches CN K-line from local binary store.
 */
public final class DbKLineAdapter implements SourceAdapter {

    /** 适配器名 — 外部按名排除（如 K 线回填跳过本地缓存源）时引用此常量。 */
    public static final String NAME = "db-kline";

    private final KlineStore repo;

    @Inject
    public DbKLineAdapter(KlineStore repo) { this.repo = repo; }

    @Override public String name() { return NAME; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var bars = repo.query(code, LocalDate.now().minusDays(60), LocalDate.now());
        if (bars.isEmpty()) return List.of();
        var content = DataUtils.formatKlineBars(bars, "日K线", "本地存储", 60);
        return List.of(new DataItem(DataCategory.MARKET, "kline", "db-kline", 8,
            Instant.now(), code, content));
    }

    /**
     * 回测/历史模式（asOfDate 非空）：一律返回空，禁止把"截至今天"的本地 K 线
     * 泄漏给历史日期（前视偏差）。历史数据应由 TopicDataResolver 按 asOf 从 KlineStore
     * 直接读取，而非经 DataFeed live fetch。
     */
    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        if (asOfDate != null) return List.of();
        return fetch(topic, code, market);
    }
}
