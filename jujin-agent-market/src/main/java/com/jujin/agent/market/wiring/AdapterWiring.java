package com.jujin.agent.market.wiring;

import com.jujin.agent.market.adapter.*;
import com.jujin.agent.market.spi.SourceAdapter;
import com.jujin.agent.market.store.AnnouncementsTopicCache;
import com.jujin.agent.market.store.FundFlowTopicCache;
import com.jujin.agent.market.store.FundamentalsTopicCache;
import com.jujin.agent.market.store.KlineTopicCache;
import com.jujin.agent.market.store.MarginTopicCache;
import com.jujin.agent.market.store.NewsTopicCache;
import com.jujin.agent.market.store.TopicCache;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.extension.Contribution;
import com.jujin.agent.market.adapter.CailianPressNewsAdapter;
import com.jujin.agent.market.adapter.CninfoAnnouncementAdapter;
import com.jujin.agent.market.adapter.DabanAdapter;
import com.jujin.agent.market.adapter.DbKLineAdapter;
import com.jujin.agent.market.adapter.EastMoneyFundamentalsAdapter;
import com.jujin.agent.market.adapter.EastMoneyNewsAdapter;
import com.jujin.agent.market.adapter.FundFlowAdapter;
import com.jujin.agent.market.adapter.FuyaoDataAdapter;
import com.jujin.agent.market.adapter.GubaSentimentAdapter;
import com.jujin.agent.market.adapter.InfowayFundamentalsAdapter;
import com.jujin.agent.market.adapter.InfowayMarketSentimentAdapter;
import com.jujin.agent.market.collect.MarginAdapter;
import com.jujin.agent.market.adapter.MootdxKLineAdapter;
import com.jujin.agent.market.adapter.SignalDataAdapter;
import com.jujin.agent.market.adapter.SinaKLineAdapter;
import com.jujin.agent.market.adapter.SinaQuoteAdapter;
import com.jujin.agent.market.adapter.TencentFqKLineAdapter;
import com.jujin.agent.market.adapter.TencentQuoteAdapter;
import com.jujin.agent.market.adapter.TickFlowKLineAdapter;
import com.jujin.agent.market.adapter.VolumePriceFundFlowAdapter;
import com.jujin.agent.market.adapter.YahooKLineAdapter;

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
        a.add(TencentQuoteAdapter.class);        a.add(SinaQuoteAdapter.class);
        a.add(TencentFqKLineAdapter.class);      // CN K 线首选（前复权，唯一持久化源）
        a.add(DbKLineAdapter.class);             // 本地读（回测/展示优先，live 采集回退）
        a.add(TickFlowKLineAdapter.class);
        a.add(SinaKLineAdapter.class);
        a.add(YahooKLineAdapter.class);
        a.add(MootdxKLineAdapter.class);
        a.add(CailianPressNewsAdapter.class);
        a.add(EastMoneyNewsAdapter.class);
        a.add(GubaSentimentAdapter.class);
        a.add(EastMoneyFundamentalsAdapter.class);
        a.add(FundFlowAdapter.class);
        a.add(VolumePriceFundFlowAdapter.class);  // 降级: K线价量推导（东财 push2 不可用时兜底）
        a.add(SignalDataAdapter.class);
        a.add(CninfoAnnouncementAdapter.class);
        a.add(InfowayFundamentalsAdapter.class);
        a.add(InfowayMarketSentimentAdapter.class);
        a.add(FuyaoDataAdapter.class);
        a.add(DabanAdapter.class);
        a.add(MarginAdapter.class);

        // ── TopicCache — TopicDataResolver 的持久缓存读取侧（自动按 topic 分发） ──
        Contribution<TopicCache> tc = b.contribute(TopicCache.class);
        tc.add(KlineTopicCache.class);
        tc.add(NewsTopicCache.class);
        tc.add(FundamentalsTopicCache.class);
        tc.add(FundFlowTopicCache.class);
        tc.add(AnnouncementsTopicCache.class);
        tc.add(MarginTopicCache.class);
    }
}
