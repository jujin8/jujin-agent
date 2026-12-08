package com.jujin.agent.local.market.wiring;

import com.jujin.agent.config.EnvCascade;

import com.jujin.agent.market.source.MarketDataFeed;

import com.jujin.agent.local.market.derive.InfowayDataEnricher;

import com.jujin.agent.local.market.derive.SectorDerivedService;

import com.jujin.agent.local.market.index.StockInfoEnricher;

import com.jujin.agent.local.market.index.StockInfoIndex;

import com.jujin.agent.local.storage.db.AnnouncementsCache;
import com.jujin.agent.local.storage.db.ConsensusCache;
import com.jujin.agent.local.market.collect.DataCollector;
import com.jujin.agent.local.storage.db.FundFlowCache;
import com.jujin.agent.local.storage.db.LimitUpCache;
import com.jujin.agent.local.storage.db.NewsCache;
import com.jujin.agent.local.storage.db.SectorCache;
import com.jujin.agent.local.market.collect.SectorCollector;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 数据域启动钩子 —— 预热、补全、关闭时刷盘。
 *
 * <p>两个预热钩子的顺序由 {@code after(...)} 钉死：{@code data.infoway-enrich}
 * 必须排在 {@code data.warmup} 之后（补的是预热过程中才发现的缺失字段）。
 *
 * <h2>为什么采集放虚拟线程</h2>
 * 名称索引是同步的（搜索接口立刻要用），但行情采集会等外部网络源响应，
 * 放同步路径上等于让 HTTP 服务起不来。所以采集丢到 {@code data-warmup} 线程。
 */
final class DataRuntimeWiring {

    private static final Logger LOG = LoggerFactory.getLogger(DataRuntimeWiring.class);

    void bind(Binder b) {
        // Warm-up — stock name index is fast, keep synchronous (needed by search API immediately).
        // Data collection is deferred to a virtual thread so the HTTP server can start serving
        // without waiting for external market-source calls. Only checks stocks stale >1 day.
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
                    // 自选是账户级数据，预热必须逐账户采集；K 线/板块缓存是全局的。
                    try {
                        var collector = c.get(DataCollector.class);
                        for (var account : c.get(com.jujin.agent.account.port.AccountDirectoryPort.class).list()) {
                            try {
                                collector.collectWatchlistIfStale(account.accountId(), 1);
                            } catch (Exception e) {
                                LOG.warn("Warm-up collect failed for {}: {}",
                                    account.accountId(), e.getMessage());
                            }
                        }
                    } catch (Exception e) {
                        LOG.warn("Warm-up account scan failed: {}", e.getMessage());
                    }
                    // Also try collecting sector snapshots (daily, best-effort)
                    int sectorCount = 0;
                    try {
                        sectorCount = c.get(SectorCollector.class).collectAll();
                    } catch (Exception e) {
                        LOG.debug("Sector warm-up skipped: {}", e.getMessage());
                    }
                    // SectorCollector 已在东财失败/缺类型时自动降级；这里只兜底
                    // “采集器连 derived 也没产出”的情况，避免重复跑一遍全量 K 线。
                    if (sectorCount == 0) {
                        try {
                            int d = c.get(SectorDerivedService.class).deriveAndStore();
                            if (d > 0) LOG.info("Warm-up derived {} sector entries from stock prices", d);
                        } catch (Exception e) {
                            LOG.debug("Sector derived warm-up skipped: {}", e.getMessage());
                        }
                    }
                    // 单机版：预热结束后在后台开跑窗口化历史回填；cloud 默认关闭。
                    try {
                        c.get(com.jujin.agent.local.market.collect.DataBackfillService.class)
                            .autoStartIfIdle();
                    } catch (Exception e) {
                        LOG.warn("Auto kline backfill skipped: {}", e.getMessage());
                    }
                });
            }
        }).after("app.events");

        // Infoway enrichment — fills missing ROE/margins after warmup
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
                closeCache(c);
                try {
                    c.get(MarketDataFeed.class).close(); // 健康探测调度器 — 平台线程，热重启必关
                } catch (Exception e) {
                    LOG.warn("Failed to close MarketDataFeed: {}", e.getMessage());
                }
            }
            private void closeCache(Container c) {
                try {
                    c.get(com.jujin.agent.local.storage.db.LimitUpCache.class).close();
                } catch (Exception e) {
                    LOG.warn("Failed to close LimitUpCache: {}", e.getMessage());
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
