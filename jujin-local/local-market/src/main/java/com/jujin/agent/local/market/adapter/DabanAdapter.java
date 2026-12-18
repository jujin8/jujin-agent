package com.jujin.agent.local.market.adapter;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.market.client.DabanClient;
import com.jujin.agent.market.client.HotStocksClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.local.storage.db.LimitUpCache;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/**
 * 打板层 + 热点归因适配器。
 *
 * <p>覆盖两个主题：
 * <ul>
 *   <li>{@link DataTopic#LIMIT_UP} — 涨停/炸板/跌停/昨涨停四池 + 打板情绪 + 涨停原因题材</li>
 *   <li>{@link DataTopic#HOT_STOCKS} — 同花顺强势股题材归因（与 LIMIT_UP 联动，实现"为什么涨停"）</li>
 * </ul>
 *
 * <p>打板层与板块热点的挂钩逻辑：
 * <ol>
 *   <li>东财涨停池 (push2ex) → 知道"谁涨停了"</li>
 *   <li>同花顺涨停揭秘 (10jqka) → 知道"为什么涨停"（题材归因）</li>
 *   <li>同花顺热点归因 (zx.10jqka) → 知道"哪些题材在涨"</li>
 *   <li>三源合一：涨停股 + 题材标签 → 题材热度分布 → 板块轮动判断</li>
 * </ol>
 */
public final class DabanAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(DabanAdapter.class);

    private final DabanClient dabanClient;
    private final HotStocksClient hotStocksClient;
    private final LimitUpCache limitUpCache;

    @Inject
    public DabanAdapter(DabanClient dabanClient, HotStocksClient hotStocksClient,
                        LimitUpCache limitUpCache) {
        this.dabanClient = dabanClient;
        this.hotStocksClient = hotStocksClient;
        this.limitUpCache = limitUpCache;
    }

    @Override public String name() { return "daban-adapter"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.LIMIT_UP, DataTopic.HOT_STOCKS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    /** 日期参数已接入；实际历史回放覆盖取决于上游，尚未验证到位。 */
    @Override
    public SourceDescriptor descriptor() {
        return new SourceDescriptor(name(), SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.ADAPTER, null,
            "打板/热点数据；日期参数已接入，实际回放覆盖待验证");
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        return fetch(topic, code, market, null);
    }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market,
                                java.time.LocalDate asOfDate) throws Exception {
        var items = new ArrayList<DataItem>();
        var now = Instant.now();
        String date = asOfDate != null
            ? asOfDate.format(DateTimeFormatter.BASIC_ISO_DATE)
            : MarketTime.today().format(DateTimeFormatter.BASIC_ISO_DATE);
        String dateDash = asOfDate != null
            ? asOfDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
            : MarketTime.today().format(DateTimeFormatter.ISO_LOCAL_DATE);

        switch (topic) {
            case LIMIT_UP -> {
                // 拉取所有数据源（先取结构化数据，再格式化为 LLM 文本）
                List<DabanClient.ZTEntry> zt = List.of();
                List<DabanClient.ZBEntry> zb = List.of();
                List<DabanClient.DTEntry> dt = List.of();
                List<DabanClient.YZTEntry> yzt = List.of();
                DabanClient.Sentiment sent = null;
                List<DabanClient.ThsLimitUpEntry> ths = List.of();
                try { zt = dabanClient.fetchZTPool(date); } catch (Exception e) { LOG.debug("ZT pool failed: {}", e.getMessage()); }
                try { zb = dabanClient.fetchZBPool(date); } catch (Exception e) { LOG.debug("ZB pool failed: {}", e.getMessage()); }
                try { dt = dabanClient.fetchDTPool(date); } catch (Exception e) { LOG.debug("DT pool failed: {}", e.getMessage()); }
                try { yzt = dabanClient.fetchYesterdayZTPool(date); } catch (Exception e) { LOG.debug("YZT pool failed: {}", e.getMessage()); }
                try { sent = dabanClient.calcSentiment(date); } catch (Exception e) { LOG.debug("Sentiment calc failed: {}", e.getMessage()); }
                try { ths = dabanClient.fetchThsLimitUp(date); } catch (Exception e) { LOG.debug("THS limit-up failed: {}", e.getMessage()); }

                // ── 格式化为 LLM 文本 ──
                if (!zt.isEmpty())
                    items.add(new DataItem(DataCategory.MARKET, "limit-up-zt", "eastmoney", 7, now, code, DabanClient.formatZTPool(zt)));
                if (!zb.isEmpty())
                    items.add(new DataItem(DataCategory.MARKET, "limit-up-zb", "eastmoney", 7, now, code, DabanClient.formatZBPool(zb)));
                if (!dt.isEmpty())
                    items.add(new DataItem(DataCategory.MARKET, "limit-up-dt", "eastmoney", 7, now, code, DabanClient.formatDTPool(dt)));
                if (!yzt.isEmpty())
                    items.add(new DataItem(DataCategory.MARKET, "limit-up-yzt", "eastmoney", 7, now, code, DabanClient.formatYesterdayZTPool(yzt)));
                if (sent != null)
                    items.add(new DataItem(DataCategory.MARKET, "limit-up-sentiment", "eastmoney", 7, now, code, DabanClient.formatSentiment(sent)));
                else if (asOfDate != null) {
                    // 历史回放时上游 sentiment 不可回放；用本地缓存里 <= asOf 的最近一条快照兜底，
                    // 来源标注为 limit-up-cache，避免与实时 eastmoney 数据混淆。
                    try {
                        var cached = limitUpCache.queryRecent(1, asOfDate);
                        if (!cached.isEmpty()) {
                            items.add(new DataItem(DataCategory.MARKET, "limit-up-sentiment",
                                "limit-up-cache", 7, now, code,
                                formatCachedSentiment(cached.get(cached.size() - 1))));
                        }
                    } catch (Exception e) {
                        LOG.debug("LimitUpCache read failed: {}", e.getMessage());
                    }
                }
                if (!ths.isEmpty())
                    items.add(new DataItem(DataCategory.CONTEXT, "limit-up-reason", "10jqka", 6, now, code, DabanClient.formatThsLimitUp(ths)));

                // ── 持久化结构化快照到 LimitUpCache（供回测/precompute 使用）──
                // **只在实时路径写**：asOf 回放时上游失败会落一个 ztCount=0 的快照，
                // 而历史缓存之后不会补正 —— 宁可这次不写，也不要写进一份假数据。
                if (asOfDate == null) {
                    try {
                        var snapDate = MarketTime.today();
                        var industryCount = new LinkedHashMap<String, Integer>();
                        var ladder = new LinkedHashMap<Integer, Integer>();
                        for (var s : zt) {
                            if (!s.industry().isBlank()) industryCount.merge(s.industry(), 1, Integer::sum);
                            int days = Math.max(1, s.limitDays());
                            ladder.merge(days, 1, Integer::sum);
                        }
                        var reasonCount = new LinkedHashMap<String, Integer>();
                        for (var r : ths) {
                            if (r.reason() != null && !r.reason().isBlank())
                                reasonCount.merge(r.reason(), 1, Integer::sum);
                        }
                        var topThemes = reasonCount.entrySet().stream()
                            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                            .limit(3)
                            .map(java.util.Map.Entry::getKey)
                            .toList();
                        double br = sent != null ? sent.breakRate() : 0;
                        int mh = sent != null ? sent.maxHeight() : 0;
                        var snap = new LimitUpCache.Snapshot(snapDate, zt.size(), zb.size(), dt.size(),
                            br, mh, ladder, industryCount, topThemes);
                        limitUpCache.append(snap);
                    } catch (Exception e) {
                        LOG.debug("LimitUpCache write failed: {}", e.getMessage());
                    }
                }
            }
            case HOT_STOCKS -> {
                try {
                    var hot = hotStocksClient.fetch(dateDash);
                    if (!hot.isEmpty()) {
                        // 原始热点列表
                        items.add(new DataItem(DataCategory.CONTEXT, "hot-stocks",
                            "10jqka", 6, now, code, HotStocksClient.format(hot)));
                        // 按题材归因分组后的热度分布
                        var grouped = hotStocksClient.groupByReason(hot);
                        if (!grouped.isEmpty())
                            items.add(new DataItem(DataCategory.CONTEXT, "hot-reasons",
                                "10jqka", 6, now, code, HotStocksClient.formatByReason(grouped)));
                    }
                } catch (Exception e) {
                    LOG.debug("Hot stocks failed: {}", e.getMessage());
                }
            }
            default -> {}
        }
        return items;
    }

    /** 历史回放兜底：把本地缓存的打板情绪快照渲染成 LLM 文本（明确标注“本地缓存”）。 */
    private static String formatCachedSentiment(LimitUpCache.Snapshot s) {
        return String.format(
            "🎯 打板情绪温度计 (%s, 本地缓存):\n  涨停%d 炸板%d(炸板率%.1f%%) 跌停%d 最高%d连板\n  连板梯队: %s",
            s.date(), s.ztCount(), s.zbCount(), s.breakRate(),
            s.dtCount(), s.maxHeight(), s.ladder());
    }
}
