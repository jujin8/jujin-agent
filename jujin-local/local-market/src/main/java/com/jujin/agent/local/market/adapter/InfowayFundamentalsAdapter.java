package com.jujin.agent.local.market.adapter;

import com.jujin.agent.market.client.InfowayClient;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.StockIdentity;
import com.jujin.agent.local.storage.db.FinDataStore;
import com.jujin.agent.storage.port.FundamentalStorePort;
import com.jujin.agent.storage.model.DataCategory;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.spi.SourceDescriptor;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Infoway financial data adapter — valuation statistics + income statement.
 *
 * <p>Writes supplementary fundamentals (ROE, margins, etc.) to SQLite fundamental.db,
 * complementing EastMoney data. PE/PB/PS go to LLM as formatted text.
 * Requires {@code INFOWAY_API_KEY} env/sysprop; gracefully disables when unset.
 */
public final class InfowayFundamentalsAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(InfowayFundamentalsAdapter.class);

    private final InfowayClient client;
    private final FundamentalStorePort finDataStore;

    /** 兼容旧测试/调用方的具体类型构造。 */
    public InfowayFundamentalsAdapter(InfowayClient client, FinDataStore finDataStore) {
        this(client, (FundamentalStorePort) finDataStore);
    }

    @Inject
    public InfowayFundamentalsAdapter(InfowayClient client, FundamentalStorePort finDataStore) {
        this.client = client;
        this.finDataStore = finDataStore;
    }

    @Override public String name() { return "infoway-fundamentals"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FINANCIALS); }
    @Override public Set<Market> markets() { return Set.of(Market.CN, Market.US, Market.HK); }

    /** 需要 INFOWAY_API_KEY；未配置时客户端不可用，适配器优雅禁用。 */
    @Override
    public SourceDescriptor descriptor() {
        return new SourceDescriptor(name(), SourceDescriptor.Mode.LIVE, SourceDescriptor.AsOfMode.NONE, SourceDescriptor.CostTier.PAID,
            "INFOWAY_API_KEY", "补齐估值/利润表；未配置 key 时自动禁用");
    }

    @Override
    public boolean isEnabled() { return client.isAvailable(); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        if (!client.isAvailable()) return List.of();

        var items = new ArrayList<DataItem>();
        var now = Instant.now();

        // 1. Valuation statistics → 基本面库 + LLM
        try {
            var stats = client.fetchStatistics(StockIdentity.of(code, market));
            if (!stats.isEmpty()) {
                items.add(new DataItem(DataCategory.FUNDAMENTALS, "valuation",
                    "infoway", 7, now, code, InfowayClient.formatStats(stats)));
                // 写入基本面库: 补充 EastMoney 可能缺失的 ROE/利润率等
                var patch = new java.util.LinkedHashMap<String, Double>();
                InfowayClient.statValue(stats, "roe").ifPresent(v -> patch.put("roe", v));
                InfowayClient.statValue(stats, "gross_margin").ifPresent(v -> patch.put("gross_margin", v));
                InfowayClient.statValue(stats, "net_margin").ifPresent(v -> patch.put("net_margin", v));
                InfowayClient.statValue(stats, "debt_to_asset").ifPresent(v -> patch.put("debt_ratio", v));
                InfowayClient.statValue(stats, "current_ratio").ifPresent(v -> patch.put("current_ratio", v));
                if (!patch.isEmpty()) finDataStore.patchLatest(code, patch);
            }
        } catch (Exception e) {
            LOG.debug("Infoway statistics failed for {}: {}", code, e.getMessage());
        }

        // 2. Income statement → LLM
        try {
            var income = client.fetchIncomeStatement(StockIdentity.of(code, market));
            if (!income.isEmpty()) {
                items.add(new DataItem(DataCategory.FUNDAMENTALS, "income",
                    "infoway", 7, now, code, InfowayClient.formatIncome(income)));
            }
        } catch (Exception e) {
            LOG.debug("Infoway income statement failed for {}: {}", code, e.getMessage());
        }

        return items;
    }
}
