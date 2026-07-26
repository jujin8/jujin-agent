package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DabanClient;
import com.jujin.agent.data.HotStocksClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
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

    @Inject
    public DabanAdapter(DabanClient dabanClient, HotStocksClient hotStocksClient) {
        this.dabanClient = dabanClient;
        this.hotStocksClient = hotStocksClient;
    }

    @Override public String name() { return "daban-adapter"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.LIMIT_UP, DataTopic.HOT_STOCKS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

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
            : LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE);
        String dateDash = asOfDate != null
            ? asOfDate.format(DateTimeFormatter.ISO_LOCAL_DATE)
            : LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE);

        switch (topic) {
            case LIMIT_UP -> {
                // 1. 东财涨停/炸板/跌停/昨涨停四池 + 情绪温度计
                try {
                    var zt = dabanClient.fetchZTPool(date);
                    if (!zt.isEmpty())
                        items.add(new DataItem(DataCategory.MARKET, "limit-up-zt",
                            "eastmoney", 7, now, code, DabanClient.formatZTPool(zt)));
                } catch (Exception e) {
                    LOG.debug("ZT pool failed: {}", e.getMessage());
                }
                try {
                    var zb = dabanClient.fetchZBPool(date);
                    if (!zb.isEmpty())
                        items.add(new DataItem(DataCategory.MARKET, "limit-up-zb",
                            "eastmoney", 7, now, code, DabanClient.formatZBPool(zb)));
                } catch (Exception e) {
                    LOG.debug("ZB pool failed: {}", e.getMessage());
                }
                try {
                    var dt = dabanClient.fetchDTPool(date);
                    if (!dt.isEmpty())
                        items.add(new DataItem(DataCategory.MARKET, "limit-up-dt",
                            "eastmoney", 7, now, code, DabanClient.formatDTPool(dt)));
                } catch (Exception e) {
                    LOG.debug("DT pool failed: {}", e.getMessage());
                }
                try {
                    var yzt = dabanClient.fetchYesterdayZTPool(date);
                    if (!yzt.isEmpty())
                        items.add(new DataItem(DataCategory.MARKET, "limit-up-yzt",
                            "eastmoney", 7, now, code, DabanClient.formatYesterdayZTPool(yzt)));
                } catch (Exception e) {
                    LOG.debug("YZT pool failed: {}", e.getMessage());
                }
                // 2. 打板情绪温度计
                try {
                    var sent = dabanClient.calcSentiment(date);
                    if (sent != null)
                        items.add(new DataItem(DataCategory.MARKET, "limit-up-sentiment",
                            "eastmoney", 7, now, code, DabanClient.formatSentiment(sent)));
                } catch (Exception e) {
                    LOG.debug("Sentiment calc failed: {}", e.getMessage());
                }
                // 3. 同花顺涨停原因题材（与板块热点挂钩的关键）
                try {
                    var ths = dabanClient.fetchThsLimitUp(date);
                    if (!ths.isEmpty())
                        items.add(new DataItem(DataCategory.CONTEXT, "limit-up-reason",
                            "10jqka", 6, now, code, DabanClient.formatThsLimitUp(ths)));
                } catch (Exception e) {
                    LOG.debug("THS limit-up failed: {}", e.getMessage());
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
}
