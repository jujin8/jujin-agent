package com.jujin.agent.data.adapter;

import com.jujin.agent.data.MarginClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.collect.MarginCache;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 融资融券适配器 — 东财 datacenter 个股明细（{@link DataTopic#MARGIN}）。
 *
 * <p>MERGE 模式下产出当日格式化的两融摘要文本（credibility 7，与资金流同级）；
 * 结构化数值由 {@link MarginCache} 独立落盘供因子引擎消费——两个消费面
 * 各取所需，不用为了因子去解析 LLM 文本。
 */
public final class MarginAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(MarginAdapter.class);

    private final MarginClient client;
    private final MarginCache marginCache;

    @Inject
    public MarginAdapter(MarginClient client, MarginCache marginCache) {
        this.client = client;
        this.marginCache = marginCache;
    }

    @Override public String name() { return "eastmoney-margin"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.MARGIN); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        try {
            LocalDate after = marginCache.latestDate(code).orElse(LocalDate.of(2000, 1, 1));
            var rows = client.fetchSince(code, after);
            if (rows.isEmpty()) {
                // 无新数据时仍读本地最新文本，保证 API 语义稳定（MERGE 后不致于空）
                var cached = marginCache.queryText(code, LocalDate.now());
                return cached.isEmpty() ? List.of() : List.of(item(code, cached.get(cached.size() - 1)));
            }
            marginCache.append(code, rows);
            var text = MarginClient.format(code, rows);
            if (text.isBlank()) return List.of();
            return List.of(item(code, text));
        } catch (Exception e) {
            LOG.warn("Margin fetch failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    private DataItem item(String code, String text) {
        return new DataItem(DataCategory.FLOW, "margin", "eastmoney", 7,
            Instant.now(), code, text);
    }
}
