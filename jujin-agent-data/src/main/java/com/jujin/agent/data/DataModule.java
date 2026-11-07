package com.jujin.agent.data;

import com.jujin.agent.data.adapter.*;
import com.jujin.agent.data.db.AnnouncementsCache;
import com.jujin.agent.data.db.AdjFactorStore;
import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.db.DataBackfillService;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.DataReadinessChecker;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.FundFlowCache;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.MarginCache;
import com.jujin.agent.data.db.ValuationCache;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.db.PrecomputedFactorStore;
import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.db.JsonlCacheBase;
import com.jujin.agent.data.db.SectorCollector;
import com.jujin.agent.data.db.LimitUpCache;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.agent.data.store.FundFlowTopicCache;
import com.jujin.agent.data.store.FundamentalsTopicCache;
import com.jujin.agent.data.store.KlineTopicCache;
import com.jujin.agent.data.store.NewsTopicCache;
import com.jujin.agent.data.store.AnnouncementsTopicCache;
import com.jujin.agent.data.store.MarginTopicCache;
import com.jujin.agent.data.store.TopicCache;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.extension.Contribution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Market data module — IoC bindings + RuntimeHooks（数据域装配点）。
 * HTTP 路由已统一迁至 app 模块 {@code com.jujin.agent.web.HttpModule}。
 */
public final class DataModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(DataModule.class);

    @Override
    public void bind(Binder b) {
        var appDir = StoragePaths.ROOT;
        var legacyDir = Path.of(System.getProperty("user.home"), ".freeway-agent");
        // 首次启动时：若新目录不存在但旧目录有数据，symlink 保证旧数据可见
        if (Files.notExists(appDir) && Files.isDirectory(legacyDir)) {
            try { Files.createSymbolicLink(appDir, legacyDir); }
            catch (Exception e) { appDir = legacyDir; }
        }

        // DbModule 由 SPI 自动加载 (META-INF/services/...ModuleEx)
        // H2 默认配置在 AgentConfigLoader 中提供（内嵌最低优先级默认值）

        // ── IoC bindings ──────────────────────────────────────
        // freeway 1.5.0 移除了 Binding.to(T instance)；预构建实例改用 provider 绑定
        // （默认 SINGLETON，只创建一次，与原语义等价）。
        final var boundAppDir = appDir;
        b.bind(Path.class).id("appDir").to(c -> boundAppDir);
        // **公开数据根**：行情/新闻/板块/两融/估值等 store 用它。
        // 与 appDir（私有根）分开之后，"程序只读 / 公开可重建 / 私有不可丢"这条
        // 三层纪律在**文件系统**上就看得见，而不只是代码约定。
        b.bind(Path.class).id("dataDir").to(c -> StoragePaths.DATA);
        b.bind(FinDataStore.class).to(FinDataStore.class);
        // 快照库：lazy provider（首次使用才建池；配置读框架级联 — 见 MarketDatabase）
        // provider 形态：freeway 不把 Container 作为可注入类型 — 它只作为
        // provider lambda 的参数出现（与框架 DbModule 同款）。
        // ── 公开库：用 freeway 自己的多库机制（NamedDatabase + DatabaseRegistry）──
        // 之前自建了一套"池 map + 自己的迁移账本"，是与框架并行的第二套机制。
        // 现在：四个非主库以 NamedDatabase 贡献进 registry，消费方统一 registry.get("quote")。
        // `fundamental` 是 freeway 主库（freeway.db.url 指向它），故不重复贡献。
        final java.util.Map<String, com.jujin.freeway.db.Database> publicDbs = new java.util.LinkedHashMap<>();
        for (String dbFile : StoragePaths.PUBLIC_DBS) {
            String key = com.jujin.agent.data.db.PublicDatabases.shortName(dbFile);
            if (StoragePaths.DB_FUNDAMENTAL.equals(dbFile)) continue;   // = primary
            var file = StoragePaths.dataDbFile(dbFile);
            var pool = com.jujin.freeway.db.PoolConfig.defaults(
                    StoragePaths.sqliteUrl(file), StoragePaths.SQLITE_USER, "")
                .withMaxSize(8).withMinIdle(1)
                .withConnectionTimeout(java.time.Duration.ofSeconds(30));
            var db = com.jujin.freeway.db.Database.create(pool);
            publicDbs.put(key, db);
            b.contribute(com.jujin.freeway.db.NamedDatabase.class)
                .add(new com.jujin.freeway.db.NamedDatabase(key, db));
        }
        b.bind(com.jujin.agent.data.db.PublicDatabases.class)
            .to(com.jujin.agent.data.db.PublicDatabases.class);
        b.bind(com.jujin.agent.data.db.MarketDatabase.class)
            .to(c -> new com.jujin.agent.data.db.MarketDatabase(c));
        b.bind(com.jujin.agent.data.db.MarketDailyStore.class)
            .to(c -> new com.jujin.agent.data.db.MarketDailyStore(
                c.get(com.jujin.agent.data.db.MarketDatabase.class).db(),
                // **必须传 QuoteBars**：只传库时 loadDay 的 barsStore 为 null，
                // NPE 被 catch 成 debug → 读取恒为空 → 回测报"缺少快照数据"
                c.get(com.jujin.agent.data.db.QuoteBars.class)));
        b.bind(HttpGateway.class).to(DefaultHttpGateway.class);   // 共享 HTTP 传输(单例、无状态)
        b.bind(EastMoneyRateLimiter.class).to(EastMoneyRateLimiter.class); // 东财统一限流
        b.bind(com.jujin.agent.data.db.DataL0Check.class)
            .to(com.jujin.agent.data.db.DataL0Check.class);
        b.bind(com.jujin.agent.data.db.PayloadStore.class)
            .to(com.jujin.agent.data.db.PayloadStore.class);
        b.bind(com.jujin.agent.data.db.QuoteBars.class)
            .to(com.jujin.agent.data.db.QuoteBars.class);
        b.bind(KlineStore.class).to(KlineStore.class);
        b.bind(AdjFactorStore.class).to(AdjFactorStore.class);
        b.bind(EastMoneyDividendClient.class).to(EastMoneyDividendClient.class);
        b.bind(KLineAmountSource.class).to(EastMoneyKLineAmountClient.class);
        b.bind(KLineAmountEnricher.class).to(KLineAmountEnricher.class);
        // 会话事件流 + 三态（exists/visible/live）
        b.bind(com.jujin.agent.data.session.SessionStore.class)
            .to(com.jujin.agent.data.session.SessionStore.class);
        // 归因埋点：node_attribution / decision_ledger（DAG 拦截器与诊断落库写）
        b.bind(com.jujin.agent.data.db.AttributionStore.class)
            .to(com.jujin.agent.data.db.AttributionStore.class);
        // 账户目录先于依赖它的 store 注册（WatchlistStore 注入 AccountStore 定数据分区）
        b.bind(AccountStore.class).to(AccountStore.class);
        b.bind(WatchlistStore.class).to(WatchlistStore.class);
        b.bind(StockInfoIndex.class).to(StockInfoIndex.class);
        b.bind(StockInfoEnricher.class).to(StockInfoEnricher.class);
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(DataFeed.class).to(DataFeed.class);
        b.bind(DataService.class).to(DataServiceImpl.class);
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(QuoteService.class).to(QuoteService.class);
        b.bind(UsQuoteClient.class).to(UsQuoteClient.class);
        b.bind(HkQuoteClient.class).to(HkQuoteClient.class);
        b.bind(UsKLineClient.class).to(UsKLineClient.class);
        b.bind(HkKLineClient.class).to(HkKLineClient.class);
        b.bind(BaiduKLineClient.class).to(BaiduKLineClient.class);
        b.bind(TickFlowClient.class).to(TickFlowClient.class);

        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(DataCollector.class).to(DataCollector.class);
        b.bind(DataBackfillService.class).to(DataBackfillService.class);
        b.bind(DataReadinessChecker.class).to(DataReadinessChecker.class);

        // ── Cache/store bindings (shared singletons for adapters) ──
        b.bind(NewsCache.class).to(NewsCache.class);

        b.bind(FundFlowCache.class).to(FundFlowCache.class);
        b.bind(SectorCache.class).to(SectorCache.class);
        b.bind(AnnouncementsCache.class).to(AnnouncementsCache.class);
        b.bind(ConsensusCache.class).to(ConsensusCache.class);
        b.bind(LimitUpCache.class).to(LimitUpCache.class);
        b.bind(CailianPressClient.class).to(CailianPressClient.class);
        b.bind(ConsensusCollector.class).to(ConsensusCollector.class);
        b.bind(MarginCache.class).to(MarginCache.class);
        b.bind(MarginClient.class).to(MarginClient.class);
        b.bind(MarginCollector.class).to(MarginCollector.class);
        b.bind(SinaAdjFactorClient.class).to(SinaAdjFactorClient.class);
        b.bind(AdjFactorValidator.class).to(AdjFactorValidator.class);
        b.bind(AdjFactorRebuildService.class).to(AdjFactorRebuildService.class);
        b.bind(ValuationCache.class).to(ValuationCache.class);
        b.bind(ValuationClient.class).to(ValuationClient.class);
        b.bind(ValuationCollector.class).to(ValuationCollector.class);
        b.bind(DabanClient.class).to(DabanClient.class);
        b.bind(HotStocksClient.class).to(HotStocksClient.class);
        b.bind(SignalDataClient.class).to(SignalDataClient.class);
        b.bind(SectorCollector.class).to(SectorCollector.class);
        b.bind(SectorAccelerationService.class).to(SectorAccelerationService.class);
        b.bind(SectorDerivedService.class).to(SectorDerivedService.class);
        b.bind(SectorRSService.class).to(SectorRSService.class);
        b.bind(FundamentalsRefreshService.class).to(FundamentalsRefreshService.class);
        b.bind(PrecomputedFactorStore.class).to(PrecomputedFactorStore.class);
        b.bind(CninfoClient.class).to(CninfoClient.class);
        b.bind(InfowayClient.class).to(InfowayClient.class);
        b.bind(TencentFqKLineClient.class).to(TencentFqKLineClient.class);
        b.bind(FuyaoClient.class).to(FuyaoClient.class);
        b.bind(WebhookClient.class).to(WebhookClient.class);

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

        // ── TopicCache — LocalDataStore 的持久缓存读取侧（自动按 topic 分发） ──
        Contribution<TopicCache> tc = b.contribute(TopicCache.class);
        tc.add(KlineTopicCache.class);
        tc.add(NewsTopicCache.class);
        tc.add(FundamentalsTopicCache.class);
        tc.add(FundFlowTopicCache.class);
        tc.add(AnnouncementsTopicCache.class);
        tc.add(MarginTopicCache.class);

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        // Warm-up — stock name index is fast, keep synchronous (needed by search API immediately).
        // Data collection is deferred to a virtual thread so the HTTP server can start serving
        // without waiting for mootdx TCP connections. Only checks stocks stale >1 day.
        b.contribute(RuntimeHook.class).add("data.warmup", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(StockInfoIndex.class).ensureLoaded();
                c.get(StockInfoEnricher.class).warmup();
                // 回测数据冻结: freeway.data.warmup.skip=true 时跳过一切数据采集
                // (watchlist 陈旧采集/板块采集会更新 K 线尾部与板块快照 → 评分微漂移 →
                // 动量混沌放大 ±110pp, 跨会话结果不可复现。冻结后同数据状态结果严格可复现)
                // 经容器级联读取（含 config.json/application.*；旧实现只走 EnvCascade，
                // 写进配置文件无效）。
                if (isWarmupSkipped(c)) {
                    LOG.info("data.warmup skipped (freeway.data.warmup.skip=true) — 回测数据冻结模式");
                    return;
                }
                Thread.ofVirtual().name("data-warmup").start(() -> {
                    try {
                        c.get(DataCollector.class).collectWatchlistIfStale(1);
                    } catch (Exception e) {
                        LOG.warn("Warm-up collect failed: {}", e.getMessage());
                    }
                    // Also try collecting sector snapshots (daily, best-effort)
                    int sectorCount = 0;
                    try {
                        sectorCount = c.get(SectorCollector.class).collectAll();
                    } catch (Exception e) {
                        LOG.debug("Sector warm-up skipped: {}", e.getMessage());
                    }
                    // Fallback: Derive sector data from component stock prices (no push2 dependency)
                    if (sectorCount < 50) {
                        try {
                            int d = c.get(SectorDerivedService.class).deriveAndStore();
                            if (d > 0) LOG.info("Warm-up derived {} sector entries from stock prices", d);
                        } catch (Exception e) {
                            LOG.debug("Sector derived warm-up skipped: {}", e.getMessage());
                        }
                    }
                });
            }
        }).after("app.events");

        // Infoway enrichment — fills missing ROE/margins after warmup
        b.bind(InfowayDataEnricher.class).to(InfowayDataEnricher.class);
        b.contribute(RuntimeHook.class).add("data.infoway-enrich", new RuntimeHook() {
            @Override public void start(Container c) {
                Thread.ofVirtual().name("infoway-enrich").start(() ->
                    c.get(InfowayDataEnricher.class).enrich());
            }
        }).after("data.warmup");

        // Flush and close async JSONL cache writers on shutdown
        b.contribute(RuntimeHook.class).add("data.cache.shutdown", new RuntimeHook() {
            @Override public void start(Container c) {}
            @Override public void stop(Container c) {
                closeCache(c, NewsCache.class);
                closeCache(c, FundFlowCache.class);
                closeCache(c, SectorCache.class);
                closeCache(c, AnnouncementsCache.class);
                closeCache(c, ConsensusCache.class);
                closeCache(c, LimitUpCache.class);
                try {
                    c.get(DataFeed.class).close(); // 健康探测调度器 — 平台线程，热重启必关
                } catch (Exception e) {
                    LOG.warn("Failed to close DataFeed: {}", e.getMessage());
                }
            }
            private void closeCache(Container c, Class<? extends JsonlCacheBase> type) {
                try {
                    c.get(type).close();
                } catch (Exception e) {
                    LOG.warn("Failed to close {}: {}", type.getSimpleName(), e.getMessage());
                }
            }
        }).after("data.warmup");
    }

    /**
     * freeway.data.warmup.skip — 经容器 {@link com.jujin.freeway.ioc.symbol.SymbolSource}
     * 级联解析。hook start 期容器已就绪，无需 EnvCascade。
     */
    private static boolean isWarmupSkipped(Container c) {
        try {
            String v = c.get(com.jujin.freeway.ioc.symbol.SymbolSource.class)
                .resolve("freeway.data.warmup.skip", "false");
            return v != null && Boolean.parseBoolean(v.trim());
        } catch (Exception e) {
            return false;
        }
    }

}
