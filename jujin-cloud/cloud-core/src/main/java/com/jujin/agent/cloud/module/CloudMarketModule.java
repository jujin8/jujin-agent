package com.jujin.agent.cloud.module;

import com.jujin.agent.cloud.adapter.cache.CloudAnnouncementTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudFundFlowTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudFundamentalsTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudIndustryTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudKlineTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudMarginTopicCache;
import com.jujin.agent.cloud.adapter.cache.CloudNewsTopicCache;
import com.jujin.agent.cloud.adapter.data.CloudDataCoverage;
import com.jujin.agent.cloud.adapter.data.CloudDataQuality;
import com.jujin.agent.cloud.adapter.data.CloudEventCoverage;
import com.jujin.agent.cloud.adapter.market.CloudDataRefresh;
import com.jujin.agent.cloud.adapter.market.CloudLatestQuote;
import com.jujin.agent.cloud.adapter.market.CloudLiveQuote;
import com.jujin.agent.cloud.adapter.market.CloudMarketCollection;
import com.jujin.agent.cloud.adapter.market.CloudMarketDataGateway;
import com.jujin.agent.cloud.adapter.market.CloudQuoteFetch;
import com.jujin.agent.cloud.adapter.market.CloudStockCatalog;
import com.jujin.agent.cloud.adapter.market.CloudStockClassification;


import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.agent.market.port.StockCatalogPort;
import com.jujin.agent.market.source.MarketDataFeed;
import com.jujin.agent.market.client.NewsClient;
import com.jujin.agent.market.client.CninfoClient;
import com.jujin.agent.market.client.FundFlowClient;
import com.jujin.agent.market.client.HttpGateway;
import com.jujin.agent.market.client.DefaultHttpGateway;
import com.jujin.agent.market.client.EastMoneyRateLimiter;
import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.market.port.LatestQuotePort;
import com.jujin.agent.market.port.QuoteFetchPort;
import com.jujin.agent.market.port.MarketDataGateway;
import com.jujin.agent.market.port.FundamentalsRefreshPort;
import com.jujin.agent.market.source.MarketDataRefreshPort;
import com.jujin.agent.market.port.SectorRSPort;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.agent.storage.port.StockProfilePort;
import com.jujin.agent.storage.port.SectorPerfPort;
import com.jujin.agent.storage.port.MarketCapPort;
import com.jujin.agent.storage.port.ValuationSnapshotPort;
import com.jujin.agent.storage.port.EventCoveragePort;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.agent.storage.port.DataQualityPort;

import java.util.List;

import java.nio.file.Path;

/**
 * Cloud market wiring. Cloud does not own local SQLite caches or market collectors;
 * its market data is supplied through engine-market ports backed by cloud storage.
 * Concrete bindings are filled only where shared analysis/worker paths require them.
 */
public final class CloudMarketModule implements ModuleEx {
    @Override public void bind(Binder b) {
        // Cloud-owned roots. Override with -Dagent.cloud.home / JJ_CLOUD_HOME.
        String configured = System.getProperty("agent.cloud.home",
            System.getenv().getOrDefault("JJ_CLOUD_HOME",
                Path.of(System.getProperty("user.home"), ".jujin-cloud-core").toString()));
        final Path home = Path.of(configured);
        final Path data = home.resolve("data");
        b.bind(Path.class).id("homeDir").to(c -> home);
        b.contribute(RuntimeHook.class).add("data.warmup", new RuntimeHook() {
            @Override public void start(Container c) { }
            @Override public void stop(Container c) { }
        });
        b.contribute(RuntimeHook.class).add("data.infoway-enrich", new RuntimeHook() {
            @Override public void start(Container c) { }
            @Override public void stop(Container c) { }
        });
        b.contribute(RuntimeHook.class).add("data.cache.shutdown", new RuntimeHook() {
            @Override public void start(Container c) { }
            @Override public void stop(Container c) {
                try {
                    c.get(com.jujin.agent.cloud.adapter.market.CloudDerivedDataRefresher.class).close();
                } catch (RuntimeException ignored) { }
            }
        });
        b.bind(Path.class).id("dataDir").to(c -> data);
        b.bind(StockCatalogPort.class).to(CloudStockCatalog.class);
        b.bind(MarketDataFeed.class).to(c -> new MarketDataFeed(List.of()));
        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(CninfoClient.class).to(CninfoClient.class);
        b.bind(HttpGateway.class).to(DefaultHttpGateway.class);
        b.bind(EastMoneyRateLimiter.class).to(EastMoneyRateLimiter.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(CloudLatestQuote.class).to(CloudLatestQuote.class);
        b.bind(LatestQuotePort.class).to(CloudLiveQuote.class);
        b.bind(MarketDataGateway.class).to(CloudMarketDataGateway.class);
        b.bind(com.jujin.agent.market.client.FundamentalsClient.class)
            .to(com.jujin.agent.market.client.FundamentalsClient.class);
        b.bind(QuoteFetchPort.class).to(CloudQuoteFetch.class);
        b.bind(FundamentalsRefreshPort.class)
            .to(com.jujin.agent.market.service.FundamentalsRefresher.class);
        b.bind(CloudDataRefresh.class).to(CloudDataRefresh.class);
        b.bind(MarketDataRefreshPort.class).to(c -> c.get(CloudDataRefresh.class));
        b.bind(com.jujin.agent.cloud.adapter.market.CloudDerivedDataRefresherPort.class)
            .to(com.jujin.agent.cloud.adapter.market.CloudDerivedDataRefresher.class);
        b.bind(com.jujin.agent.market.client.MarginClient.class)
            .to(c -> new com.jujin.agent.market.client.MarginClient(c.get(HttpGateway.class)));
        b.bind(com.jujin.agent.market.client.ValuationClient.class)
            .to(c -> new com.jujin.agent.market.client.ValuationClient(c.get(HttpGateway.class)));
        b.bind(com.jujin.agent.market.port.MarketCollectionPort.class)
            .to(CloudMarketCollection.class);
        b.bind(SectorRSPort.class)
            .to(com.jujin.agent.market.service.SectorRS.class);
        b.bind(com.jujin.agent.market.derive.SectorAccelerationService.class)
            .to(com.jujin.agent.market.derive.SectorAccelerationService.class);
        b.bind(com.jujin.agent.market.client.SignalDataClient.class)
            .to(com.jujin.agent.market.client.SignalDataClient.class);
        b.bind(com.jujin.agent.market.collect.ConsensusCollector.class)
            .to(com.jujin.agent.market.collect.ConsensusCollector.class);
        b.bind(com.jujin.agent.market.collect.SectorBoardCollector.class)
            .to(com.jujin.agent.market.collect.SectorBoardCollector.class);
        b.bind(com.jujin.agent.market.derive.SectorDerivePort.class)
            .to(com.jujin.agent.market.derive.SectorDeriver.class);
        b.bind(CloudStockClassification.class).to(CloudStockClassification.class);
        b.bind(StockClassificationPort.class).to(c -> c.get(CloudStockClassification.class));
        b.bind(StockProfilePort.class).to(c -> c.get(CloudStockClassification.class));
        b.bind(com.jujin.agent.market.service.SectorPerformanceService.class)
            .to(com.jujin.agent.market.service.SectorPerformanceService.class);
        b.bind(SectorPerfPort.class)
            .to(c -> c.get(com.jujin.agent.market.service.SectorPerformanceService.class));
        b.bind(MarketCapPort.class).to(c -> (MarketCapPort) date ->
            c.get(com.jujin.agent.cloud.store.market.PostgresValuationStore.class).marketCaps(date));
        b.bind(ValuationSnapshotPort.class).to(c -> (ValuationSnapshotPort) date ->
            c.get(com.jujin.agent.cloud.store.market.PostgresValuationStore.class).snapshot(date));
        b.bind(EventCoveragePort.class).to(CloudEventCoverage.class);
        b.bind(DataCoveragePort.class).to(CloudDataCoverage.class);
        b.bind(DataQualityPort.class).to(CloudDataQuality.class);

        // 诊断分析师的 topic 读取侧：cloud 没有本地实时适配器，持久缓存直接读 PostgreSQL。
        var topicCaches = b.contribute(com.jujin.agent.market.store.TopicCache.class);
        topicCaches.addDeferred(CloudKlineTopicCache.class);
        topicCaches.addDeferred(CloudFundamentalsTopicCache.class);
        topicCaches.addDeferred(CloudNewsTopicCache.class);
        topicCaches.addDeferred(CloudAnnouncementTopicCache.class);
        topicCaches.addDeferred(CloudMarginTopicCache.class);
        topicCaches.addDeferred(CloudFundFlowTopicCache.class);
        topicCaches.addDeferred(CloudIndustryTopicCache.class);
    }
}
