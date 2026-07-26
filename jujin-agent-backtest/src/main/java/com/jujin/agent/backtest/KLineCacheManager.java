package com.jujin.agent.backtest;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;

import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程级 K 线缓存管理器 — 由 KlineMarketDataAccess 和 ScoringSignalProvider 共享，
 * 避免并行回测/校准时同一数据被缓存两份。
 *
 * <p>可通过 {@code new KLineCacheManager()} 创建独立实例，静态方法使用默认共享实例。
 */
final class KLineCacheManager {

    private static final ConcurrentHashMap<String, List<KLineBar>> klineCache = new ConcurrentHashMap<>();

    KLineCacheManager() {}

    /** 获取或惰性加载 K 线数据（静态共享实例）。 */
    static List<KLineBar> getOrLoad(String code, KlineStore store, Market market,
                                    LocalDate from, LocalDate to) {
        return cacheComputeIfAbsent(klineCache, code, store, market, from, to);
    }

    /** 以 asOf 为基准向后回溯 lookbackDays 天。 */
    static List<KLineBar> getOrLoad(String code, KlineStore store, Market market,
                                    LocalDate asOf, int lookbackDays) {
        return getOrLoad(code, store, market, asOf.minusDays(lookbackDays), asOf);
    }

    /** 仅查询，不加载。供 KlineMarketDataAccess 的越界检测用。 */
    static List<KLineBar> get(String code) {
        return klineCache.get(code);
    }

    /** 显式写入缓存（覆盖 / 强制刷新）。 */
    static void put(String code, List<KLineBar> bars) {
        if (bars != null) klineCache.put(code, bars);
    }

    /** 清空缓存 — 测试隔离用。 */
    static void clear() { klineCache.clear(); }

    /** 获取当前缓存大小。 */
    static int size() { return klineCache.size(); }

    // ── 实例方法 ──

    private final ConcurrentHashMap<String, List<KLineBar>> instanceCache = new ConcurrentHashMap<>();

    public List<KLineBar> instanceGetOrLoad(String code, KlineStore store, Market market,
                                             LocalDate from, LocalDate to) {
        return cacheComputeIfAbsent(instanceCache, code, store, market, from, to);
    }

    public List<KLineBar> instanceGetOrLoad(String code, KlineStore store, Market market,
                                             LocalDate asOf, int lookbackDays) {
        return instanceGetOrLoad(code, store, market, asOf.minusDays(lookbackDays), asOf);
    }

    public void instanceClear() { instanceCache.clear(); }

    private static List<KLineBar> cacheComputeIfAbsent(ConcurrentHashMap<String, List<KLineBar>> cache,
                                                         String code, KlineStore store, Market market,
                                                         LocalDate from, LocalDate to) {
        return cache.computeIfAbsent(code, k ->
            store.query(code, market, KlineStore.Period.DAILY, from, to));
    }
}
