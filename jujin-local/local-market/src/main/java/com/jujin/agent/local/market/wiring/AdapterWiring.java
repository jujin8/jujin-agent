package com.jujin.agent.local.market.wiring;

import com.jujin.agent.local.market.adapter.*;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.local.market.store.AnnouncementsTopicCache;
import com.jujin.agent.local.market.store.FundFlowTopicCache;
import com.jujin.agent.local.market.store.FundamentalsTopicCache;
import com.jujin.agent.local.market.store.KlineTopicCache;
import com.jujin.agent.local.market.store.MarginTopicCache;
import com.jujin.agent.local.market.store.NewsTopicCache;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.extension.Contribution;
import com.jujin.agent.local.market.adapter.CailianPressNewsAdapter;
import com.jujin.agent.local.market.adapter.CninfoAnnouncementAdapter;
import com.jujin.agent.local.market.adapter.DabanAdapter;
import com.jujin.agent.local.market.adapter.DbKLineAdapter;
import com.jujin.agent.local.market.adapter.EastMoneyFundamentalsAdapter;
import com.jujin.agent.local.market.adapter.EastMoneyNewsAdapter;
import com.jujin.agent.local.market.adapter.FundFlowAdapter;
import com.jujin.agent.local.market.adapter.FuyaoDataAdapter;
import com.jujin.agent.local.market.adapter.GubaSentimentAdapter;
import com.jujin.agent.local.market.adapter.InfowayFundamentalsAdapter;
import com.jujin.agent.local.market.adapter.InfowayMarketSentimentAdapter;
import com.jujin.agent.local.market.collect.MarginAdapter;
import com.jujin.agent.local.market.adapter.SignalDataAdapter;
import com.jujin.agent.local.market.adapter.SinaKLineAdapter;
import com.jujin.agent.local.market.adapter.SinaQuoteAdapter;
import com.jujin.agent.local.market.adapter.TencentFqKLineAdapter;
import com.jujin.agent.local.market.adapter.TencentQuoteAdapter;
import com.jujin.agent.local.market.adapter.TickFlowKLineAdapter;
import com.jujin.agent.local.market.adapter.VolumePriceFundFlowAdapter;
import com.jujin.agent.local.market.adapter.YahooKLineAdapter;

/**
 * 数据源适配器与持久缓存读取侧。
 *
 * <h2>{@code add(...)} 的顺序就是降级优先级</h2>
 * 同一条数据（如 K 线）有多个来源时，谁先注册谁先被尝试。调整顺序 =
 * 调整线上取数策略，**不要顺手重排**：例如 {@code TencentFqKLine} 在前是
 * "前复权、唯一持久化源"，{@code DbKLine} 紧随其后让回测/展示优先读本地。
 *
 * <p>{@code TopicCache} 按 topic 分发，是 TopicDataResolver 的持久缓存读取侧。
 */
final class AdapterWiring {

    void bind(Binder b) {
        // ── Adapters — contribute order = fallback priority ──
        // add(Class) auto-instantiates via container, resolving @Inject constructors
        Contribution<SourceAdapter> a = b.contribute(SourceAdapter.class);
        a.addDeferred(TencentQuoteAdapter.class);        a.addDeferred(SinaQuoteAdapter.class);
        a.addDeferred(TencentFqKLineAdapter.class);      // CN K 线首选（前复权，CN K 线唯一持久化源）
        a.addDeferred(DbKLineAdapter.class);             // 本地读（回测/展示优先，live 采集回退）
        a.addDeferred(TickFlowKLineAdapter.class);
        a.addDeferred(SinaKLineAdapter.class);
        a.addDeferred(YahooKLineAdapter.class);
        a.addDeferred(CailianPressNewsAdapter.class);
        a.addDeferred(EastMoneyNewsAdapter.class);
        a.addDeferred(GubaSentimentAdapter.class);
        a.addDeferred(EastMoneyFundamentalsAdapter.class);
        a.addDeferred(FundFlowAdapter.class);
        a.addDeferred(VolumePriceFundFlowAdapter.class);  // 降级: K线价量推导（东财 push2 不可用时兜底）
        a.addDeferred(SignalDataAdapter.class);
        a.addDeferred(CninfoAnnouncementAdapter.class);
        a.addDeferred(InfowayFundamentalsAdapter.class);
        a.addDeferred(InfowayMarketSentimentAdapter.class);
        a.addDeferred(FuyaoDataAdapter.class);
        a.addDeferred(DabanAdapter.class);
        a.addDeferred(MarginAdapter.class);

        // ── TopicCache — TopicDataResolver 的持久缓存读取侧（自动按 topic 分发） ──
        Contribution<TopicCache> tc = b.contribute(TopicCache.class);
        tc.addDeferred(KlineTopicCache.class);
        tc.addDeferred(NewsTopicCache.class);
        tc.addDeferred(FundamentalsTopicCache.class);
        tc.addDeferred(FundFlowTopicCache.class);
        tc.addDeferred(AnnouncementsTopicCache.class);
        tc.addDeferred(MarginTopicCache.class);
    }
}
