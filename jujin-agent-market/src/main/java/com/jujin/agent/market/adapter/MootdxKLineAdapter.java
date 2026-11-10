package com.jujin.agent.market.adapter;

import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.Market;
import com.jujin.agent.market.client.MootdxClient;
import com.jujin.agent.storage.db.KlineStore;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** Fetches daily/weekly/monthly K-line via TDX protocol (mootdx TCP). CN only. */
public final class MootdxKLineAdapter implements SourceAdapter {

    private final KlineStore klineStore;
    private final MootdxClient client;

    @Inject
    public MootdxKLineAdapter(KlineStore klineStore, MootdxClient client) {
        this.klineStore = klineStore;
        this.client = client;
    }

    @Override public String name() { return "mootdx-kline"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY, DataTopic.KLINE_WEEKLY, DataTopic.KLINE_MONTHLY); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var period = switch (topic) {
            case KLINE_WEEKLY -> MootdxClient.Period.WEEKLY;
            case KLINE_MONTHLY -> MootdxClient.Period.MONTHLY;
            default -> MootdxClient.Period.DAILY;
        };
        // 深度 = 因子引擎最大回看窗口（250 根）+ 余量，取 mootdx 单页上限 800（一次一页拉完）。
        // 修复：旧值 120 低于 ROADMAP/HORIZON_DIST/WAVE_POSITION 等因子的 250 根需求，
        // 导致实时采集后这些因子永远"K线不足"被跳过 → 被迫手动回填历史（耗时）。
        // KlineStore.upsert 按日期去重合并，提高深度不会重复写，仅补缺失。
        int count = topic == DataTopic.KLINE_DAILY ? 800 : 800;
        var bars = client.kline(code, period, count);
        if (bars.isEmpty()) return List.of();
        // 注意：不再写入 KlineStore —— CN K 线由腾讯前复权适配器(TencentFqKLineAdapter)唯一持久化。
        // Mootdx 返回不复权原始价，除权日跳空会把送转误判为亏损；此处仅作展示/回退源。
        String label = topic == DataTopic.KLINE_DAILY ? "日K线" : topic == DataTopic.KLINE_WEEKLY ? "周线" : "月线";
        var subCat = topic == DataTopic.KLINE_DAILY ? "kline" : topic == DataTopic.KLINE_WEEKLY ? "weekly-kline" : "monthly-kline";
        var content = DataUtils.formatKlineBars(bars, label, "TDX/mootdx", 60);
        return List.of(new DataItem(DataCategory.MARKET, subCat, "mootdx", 8, Instant.now(), code, content));
    }
}
