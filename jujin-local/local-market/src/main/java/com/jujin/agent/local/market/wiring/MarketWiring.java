package com.jujin.agent.local.market.wiring;

import com.jujin.agent.market.collect.DataBackfillReadPorts;
import com.jujin.agent.local.storage.db.FinDataStore;

import com.jujin.agent.local.market.derive.InfowayDataEnricher;

import com.jujin.agent.market.client.WebhookClient;

import com.jujin.agent.market.client.FuyaoClient;

import com.jujin.agent.market.client.TencentFqKLineClient;

import com.jujin.agent.market.client.InfowayClient;

import com.jujin.agent.market.client.CninfoClient;

import com.jujin.agent.local.market.service.FundamentalsRefreshService;


import com.jujin.agent.local.market.derive.SectorDerivedService;

import com.jujin.agent.market.derive.SectorAccelerationService;

import com.jujin.agent.market.client.SignalDataClient;

import com.jujin.agent.market.client.HotStocksClient;

import com.jujin.agent.market.client.DabanClient;

import com.jujin.agent.local.market.collect.ValuationCollector;

import com.jujin.agent.market.client.ValuationClient;

import com.jujin.agent.local.market.derive.AdjFactorRebuildService;

import com.jujin.agent.local.market.derive.AdjFactorValidator;

import com.jujin.agent.market.client.SinaAdjFactorClient;

import com.jujin.agent.local.market.collect.MarginCollector;

import com.jujin.agent.market.client.MarginClient;

import com.jujin.agent.market.collect.ConsensusCollector;

import com.jujin.agent.market.client.CailianPressClient;

import com.jujin.agent.market.client.FundFlowClient;

import com.jujin.agent.market.client.NewsClient;

import com.jujin.agent.market.client.TickFlowClient;


import com.jujin.agent.market.client.HkKLineClient;

import com.jujin.agent.market.client.UsKLineClient;

import com.jujin.agent.market.client.HkQuoteClient;

import com.jujin.agent.market.client.UsQuoteClient;

import com.jujin.agent.local.market.service.QuoteService;

import com.jujin.agent.market.client.FundamentalsClient;

import com.jujin.agent.market.client.TencentQuoteClient;
import com.jujin.agent.market.port.LatestQuotePort;


import com.jujin.agent.local.market.derive.KLineAmountEnricher;

import com.jujin.agent.local.market.client.KLineAmountSource;

import com.jujin.agent.local.market.client.EastMoneyKLineAmountClient;

import com.jujin.agent.market.client.EastMoneyDividendClient;

import com.jujin.agent.market.client.EastMoneyRateLimiter;

import com.jujin.agent.market.client.HttpGateway;

import com.jujin.agent.market.client.DefaultHttpGateway;

import com.jujin.agent.local.storage.db.AnnouncementsCache;
import com.jujin.agent.local.storage.db.ConsensusCache;
import com.jujin.agent.local.market.collect.DataBackfillService;
import com.jujin.agent.local.market.collect.DataCollector;
import com.jujin.agent.local.market.health.DataReadinessChecker;
import com.jujin.agent.local.storage.db.FundFlowCache;
import com.jujin.agent.local.storage.db.LimitUpCache;
import com.jujin.agent.local.market.collect.MarginCache;
import com.jujin.agent.local.storage.db.NewsCache;
import com.jujin.agent.local.storage.db.PrecomputedFactorStore;
import com.jujin.agent.local.storage.db.SectorCache;
import com.jujin.agent.local.market.collect.SectorCollector;
import com.jujin.agent.local.market.collect.ValuationCache;
import com.jujin.freeway.ioc.Binder;

/**
 * 行情侧客户端、采集/回填服务与各类缓存。
 *
 * <p>这一块全是"跟外部渠道打交道"的东西：统一 HTTP 传输、东财限流、
 * 各源客户端（腾讯/东财/新浪/富途…）、采集与回填服务、
 * 以及解析结果的本地缓存。它们都无状态或有自管持久化，直绑即可。
 */
final class MarketWiring {

    void bind(Binder b) {
        b.bind(HttpGateway.class).to(DefaultHttpGateway.class);   // 共享 HTTP 传输(单例、无状态)
        b.bind(EastMoneyRateLimiter.class).to(EastMoneyRateLimiter.class); // 东财统一限流
        b.bind(EastMoneyDividendClient.class).to(EastMoneyDividendClient.class);
        b.bind(KLineAmountSource.class).to(EastMoneyKLineAmountClient.class);
        b.bind(KLineAmountEnricher.class).to(KLineAmountEnricher.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(QuoteService.class).to(QuoteService.class);
        b.bind(LatestQuotePort.class).to(c -> c.get(QuoteService.class));
        b.bind(UsQuoteClient.class).to(UsQuoteClient.class);
        b.bind(HkQuoteClient.class).to(HkQuoteClient.class);
        b.bind(UsKLineClient.class).to(UsKLineClient.class);
        b.bind(HkKLineClient.class).to(HkKLineClient.class);
        b.bind(TickFlowClient.class).to(TickFlowClient.class);

        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(DataCollector.class).to(DataCollector.class);
        // 调度器 collect/weekly-collect 通过容器取任务定义；漏绑时两个任务每次
        // 都以 "No service registered" 失败，且启动不会报错（2026-11 实际踩过）。
        b.bind(com.jujin.agent.local.market.collect.MarketCollectionTasks.class)
            .to(com.jujin.agent.local.market.collect.MarketCollectionTasks.class);
        b.bind(DataBackfillService.class).to(DataBackfillService.class);
        b.bind(com.jujin.agent.local.market.derive.PeriodRebuildService.class)
            .to(com.jujin.agent.local.market.derive.PeriodRebuildService.class);
        b.bind(DataReadinessChecker.class).to(DataReadinessChecker.class);

        // ── Cache/store bindings (shared singletons for adapters) ──
        b.bind(NewsCache.class).to(NewsCache.class);
        b.bind(com.jujin.agent.storage.port.NewsPort.class).to(c -> c.get(NewsCache.class));
        b.bind(com.jujin.agent.storage.port.NewsWritePort.class).to(c -> c.get(NewsCache.class));

        b.bind(FundFlowCache.class).to(FundFlowCache.class);
        b.bind(com.jujin.agent.storage.port.FundFlowPort.class).to(c -> c.get(FundFlowCache.class));
        b.bind(com.jujin.agent.storage.port.FundFlowWritePort.class)
            .to(c -> c.get(FundFlowCache.class));
        b.bind(SectorCache.class).to(SectorCache.class);
        b.bind(com.jujin.agent.storage.port.SectorPort.class).to(c -> c.get(SectorCache.class));
        b.bind(com.jujin.agent.storage.port.SectorWritePort.class)
            .to(c -> c.get(SectorCache.class));
        b.bind(AnnouncementsCache.class).to(AnnouncementsCache.class);
        b.bind(com.jujin.agent.storage.port.AnnouncementPort.class).to(c -> c.get(AnnouncementsCache.class));
        b.bind(com.jujin.agent.storage.port.AnnouncementWritePort.class)
            .to(c -> c.get(AnnouncementsCache.class));
        b.bind(ConsensusCache.class).to(ConsensusCache.class);
        b.bind(com.jujin.agent.storage.port.ConsensusPort.class).to(c -> c.get(ConsensusCache.class));
        b.bind(com.jujin.agent.storage.port.ConsensusWritePort.class)
            .to(c -> c.get(ConsensusCache.class));
        b.bind(LimitUpCache.class).to(LimitUpCache.class);
        b.bind(CailianPressClient.class).to(CailianPressClient.class);
        b.bind(ConsensusCollector.class).to(ConsensusCollector.class);
        b.bind(MarginCache.class).to(MarginCache.class);
        b.bind(com.jujin.agent.storage.port.MarginPort.class).to(c -> c.get(MarginCache.class));
        b.bind(com.jujin.agent.market.port.MarginWritePort.class)
            .to(c -> c.get(MarginCache.class));
        b.bind(DataBackfillReadPorts.class).to(c -> new DataBackfillReadPorts(
            c.get(NewsCache.class), c.get(FinDataStore.class), c.get(FundFlowCache.class),
            c.get(AnnouncementsCache.class), c.get(ConsensusCache.class)));
        b.bind(MarginClient.class).to(MarginClient.class);
        b.bind(MarginCollector.class).to(MarginCollector.class);
        b.bind(SinaAdjFactorClient.class).to(SinaAdjFactorClient.class);
        b.bind(AdjFactorValidator.class).to(AdjFactorValidator.class);
        b.bind(AdjFactorRebuildService.class).to(AdjFactorRebuildService.class);
        b.bind(ValuationCache.class).to(ValuationCache.class);
        b.bind(com.jujin.agent.storage.port.ValuationPort.class).to(c -> c.get(ValuationCache.class));
        b.bind(com.jujin.agent.market.port.ValuationWritePort.class)
            .to(c -> c.get(ValuationCache.class));
        b.bind(ValuationClient.class).to(ValuationClient.class);
        b.bind(ValuationCollector.class).to(ValuationCollector.class);
        b.bind(DabanClient.class).to(DabanClient.class);
        b.bind(HotStocksClient.class).to(HotStocksClient.class);
        b.bind(SignalDataClient.class).to(SignalDataClient.class);
        b.bind(SectorCollector.class).to(SectorCollector.class);
        b.bind(SectorAccelerationService.class).to(SectorAccelerationService.class);
        b.bind(SectorDerivedService.class).to(SectorDerivedService.class);
        b.bind(com.jujin.agent.market.service.SectorRS.class)
            .to(com.jujin.agent.market.service.SectorRS.class);
        b.bind(com.jujin.agent.market.port.SectorRSPort.class)
            .to(com.jujin.agent.market.service.SectorRS.class);
        b.bind(FundamentalsRefreshService.class).to(FundamentalsRefreshService.class);
        b.bind(com.jujin.agent.market.port.FundamentalsRefreshPort.class)
            .to(FundamentalsRefreshService.class);
        b.bind(PrecomputedFactorStore.class).to(PrecomputedFactorStore.class);
        b.bind(com.jujin.agent.storage.port.FactorStorePort.class)
            .to(c -> c.get(PrecomputedFactorStore.class));
        // 维护端口（清空/重建）与读端口同一个实现，但**形状分开**：删数不该挂在读端口上
        b.bind(com.jujin.agent.storage.port.FactorMaintenancePort.class).to(c -> c.get(com.jujin.agent.local.storage.db.PrecomputedFactorStore.class));
        b.bind(com.jujin.agent.storage.port.FactorWriteSessionPort.class)
            .to(c -> com.jujin.agent.storage.port.FactorWriteSessionPort.INLINE);
        b.bind(CninfoClient.class).to(CninfoClient.class);
        b.bind(InfowayClient.class).to(InfowayClient.class);
        b.bind(TencentFqKLineClient.class).to(TencentFqKLineClient.class);
        b.bind(FuyaoClient.class).to(FuyaoClient.class);
        b.bind(WebhookClient.class).to(WebhookClient.class);
        b.bind(InfowayDataEnricher.class).to(InfowayDataEnricher.class);
    }
}
