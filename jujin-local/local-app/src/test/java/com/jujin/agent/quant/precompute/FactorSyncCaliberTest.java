package com.jujin.agent.quant.precompute;

import com.jujin.agent.local.market.index.StockInfoIndex;
import com.jujin.agent.quant.factor.FactorEngine;
import com.jujin.agent.quant.factor.SectorHeatService;
import com.jujin.agent.quant.factor.TechPrecomputeService;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoreFormat;
import com.jujin.agent.storage.model.KlinePeriod;
import com.jujin.agent.storage.model.SectorDay;
import com.jujin.agent.storage.port.CaliberPort;
import com.jujin.agent.storage.port.FactorCaliber;
import com.jujin.agent.storage.port.FactorRow;
import com.jujin.agent.storage.port.FactorStorePort;
import com.jujin.agent.storage.port.FundamentalPort;
import com.jujin.agent.storage.port.KlineReadPort;
import com.jujin.agent.storage.port.QuoteUnits;
import com.jujin.agent.storage.port.SectorPort;
import com.jujin.agent.storage.port.TechRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 口径迁移后的**自愈闭环**：{@code sync()} 发现 factor 口径过期必须直接全量重算，
 * 而不是走增量被拒/等周末任务。
 *
 * <ul>
 *   <li>stale + sync → 清库、从 1990-01-01 重算、成功后写回 CURRENT；</li>
 *   <li>CURRENT + sync → 仍走"已是最新/增量"，不触发全量；</li>
 *   <li>已有预计算在跑 → sync 只报告进行中，不重复启动。</li>
 * </ul>
 *
 * <p>用空行情桩把全量路径跑成"零数据"形式 —— 验证的是**编排**，不是因子数值。
 */
class FactorSyncCaliberTest {

    @TempDir Path dir;

    // ═══════════════════════════════════════════════════════════════
    // 桩
    // ═══════════════════════════════════════════════════════════════

    /** factor 口径与 quote 成交额标记分开存：只有 quote 侧确认万元才允许写 CURRENT。 */
    private static final class FakeCaliber implements CaliberPort {
        private String factorValue;
        private String quoteUnits;
        private final boolean throwOnFactorRead;

        FakeCaliber(String factorValue) { this(factorValue, com.jujin.agent.storage.port.QuoteUnits.WAN); }

        FakeCaliber(String factorValue, String quoteUnits) {
            this(factorValue, quoteUnits, false);
        }

        FakeCaliber(String factorValue, String quoteUnits, boolean throwOnFactorRead) {
            this.factorValue = factorValue;
            this.quoteUnits = quoteUnits;
            this.throwOnFactorRead = throwOnFactorRead;
        }

        @Override public String caliber(String dbName, String key) {
            if (!isQuote(dbName) && throwOnFactorRead) {
                throw new IllegalStateException("模拟读失败：数据库被其它进程占用");
            }
            return isQuote(dbName) ? quoteUnits : factorValue;
        }

        @Override public void putCaliber(String dbName, String key, String v) {
            if (isQuote(dbName)) quoteUnits = v;
            else factorValue = v;
        }

        private static boolean isQuote(String dbName) {
            return com.jujin.agent.config.StoragePaths.DB_QUOTE.equals(dbName);
        }
    }

    private static final class FakeStore implements FactorStorePort {
        private final LocalDate latest;
        private int truncateCalls;

        FakeStore(LocalDate latest) { this.latest = latest; }

        @Override public Map<String, Map<String, Double>> getAllFactorsForDate(LocalDate asOf) {
            return Map.of();
        }
        @Override public Map<String, Map<String, Double>> getAllTechForDate(LocalDate asOf) {
            return Map.of();
        }
        @Override public Map<String, Double> getFactors(String code, LocalDate asOf) {
            return Map.of();
        }
        @Override public List<LocalDate> availableDates() {
            return latest == null ? List.of() : List.of(latest);
        }
        @Override public Optional<LocalDate> latestAvailableDate() {
            return Optional.ofNullable(latest);
        }
        @Override public long totalFactorCount() { return 0; }
        @Override public void upsertFactorsBatch(List<FactorRow> rows) {}
        @Override public void upsertTechBatch(List<TechRow> rows) {}
        @Override public void truncateAll() { truncateCalls++; }
    }

    private static final class FakeKline implements KlineReadPort {
        private final LocalDate latest;

        FakeKline(LocalDate latest) { this.latest = latest; }

        @Override public List<KLineBar> query(String code, Market market, KlinePeriod period,
                                              LocalDate from, LocalDate to) {
            return List.of();
        }
        @Override public List<KLineBar> queryRaw(String code, Market market, KlinePeriod period,
                                                 LocalDate from, LocalDate to) {
            return List.of();
        }
        @Override public List<KLineBar> queryIndex(String code, Market market, KlinePeriod period,
                                                   LocalDate from, LocalDate to) {
            return List.of();
        }
        @Override public Optional<LocalDate> latestDate(String code, Market market,
                                                        KlinePeriod period) {
            return Optional.ofNullable(latest);
        }
        @Override public Optional<LocalDate> earliestDate(String code, Market market,
                                                          KlinePeriod period) {
            return Optional.empty();
        }
        @Override public long count(String code, Market market, KlinePeriod period) { return 0; }
    }

    /** 无板块快照 —— 预计算的市场上下文走空热度。 */
    private static final SectorPort NO_SECTORS = new SectorPort() {
        @Override public Optional<LocalDate> latestDate(String source, String type) {
            return Optional.empty();
        }
        @Override public List<SectorDay> query(String source, String type,
                                               LocalDate from, LocalDate to) {
            return List.of();
        }
        @Override public List<String[]> distinctSources() { return List.of(); }
        @Override public String signature() { return ""; }
    };

    // ═══════════════════════════════════════════════════════════════
    // 装配
    // ═══════════════════════════════════════════════════════════════

    /** 一只 CN 股票的索引 + 空行情：让全量/增量路径真正跑到"落库+写口径"那一步。 */
    private FactorPrecomputeService service(FakeStore store, FakeCaliber caliber,
                                            LocalDate l1Latest) throws Exception {
        var marketDir = dir.resolve("market");
        Files.createDirectories(marketDir);
        Files.writeString(marketDir.resolve("stocks.jsonl"),
            StoreFormat.metaLine("stocks", 1) + "\n"
                + "{\"code\":\"600519\",\"name\":\"Moutai\",\"market\":\"CN\"}\n");

        var index = new StockInfoIndex(dir, null);
        var kline = new FakeKline(l1Latest);
        FundamentalPort fin = (code, asOf, publishLagDays, maxQuarters) -> List.of();
        var engine = new FactorEngine(kline, fin, null, null, null, null, null);
        var sector = new SectorHeatService(NO_SECTORS, new com.jujin.agent.local.adapters.quant.LocalSectorHistory(NO_SECTORS, index));
        var tech = new TechPrecomputeService(kline, index, store);
        return new FactorPrecomputeService(engine, index, kline, fin, store, caliber,
            null, sector, tech, null, null, null, null);
    }

    // ═══════════════════════════════════════════════════════════════
    // 用例
    // ═══════════════════════════════════════════════════════════════

    @Test
    void staleCaliberTriggersFullRecomputeAndWritesCurrent() throws Exception {
        // L2 为空也要自愈：迁移后旧因子已不可信，不能以"请先初始化"把闭环留在半路
        var store = new FakeStore(null);
        var caliber = new FakeCaliber(FactorCaliber.STALE_AMOUNT_WAN);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var r = svc.sync();

        assertTrue(r.synced(), r.message());
        assertEquals(LocalDate.of(1990, 1, 1), r.from(), "口径过期必须从 1990-01-01 全量重算");
        assertEquals(LocalDate.of(1990, 1, 31), r.to());
        assertTrue(r.message().contains("全量"), r.message());
        assertEquals(1, store.truncateCalls, "旧口径因子必须先清空");
        assertEquals(FactorCaliber.CURRENT, caliber.factorValue, "成功后必须写回当前口径");
        assertFalse(FactorPrecomputeService.isRunning(), "运行锁必须释放");
    }

    /** quote 侧没有万元标记：不预计算、不清库、不写 CURRENT（宁可保持过期）。 */
    @Test
    void missingQuoteAmountMarkerBlocksRecomputeAndCurrent() throws Exception {
        var store = new FakeStore(null);
        var caliber = new FakeCaliber(FactorCaliber.STALE_AMOUNT_WAN, /*quoteUnits=*/ null);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var r = svc.sync();

        assertFalse(r.synced(), r.message());
        assertTrue(r.message().contains("成交额单位未确认"), r.message());
        assertEquals(0, store.truncateCalls, "口径未确认时不得清库");
        assertEquals(FactorCaliber.STALE_AMOUNT_WAN, caliber.factorValue,
            "不得把因子标成当前口径");
        assertFalse(FactorPrecomputeService.isRunning(), "运行锁必须释放");
    }

    /** 读口径失败：sync 返回可读结果，调度链不以异常结束，也不清库。 */
    @Test
    void syncReturnsReadableResultWhenCaliberReadFails() throws Exception {
        var store = new FakeStore(LocalDate.of(1990, 1, 31));
        var caliber = new FakeCaliber(FactorCaliber.CURRENT, QuoteUnits.WAN, true);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var r = svc.sync();

        assertFalse(r.synced(), r.message());
        assertTrue(r.message().contains("读取口径失败"), r.message());
        assertEquals(0, store.truncateCalls);
        assertFalse(FactorPrecomputeService.isRunning());
    }

    /** 纵深防御：增量预计算同样要求 quote 已确认万元（不能绕过 sync/全量的守卫）。 */
    @Test
    void incrementalRequiresQuoteAmountMarker() throws Exception {
        var store = new FakeStore(LocalDate.of(1990, 1, 20));
        var caliber = new FakeCaliber(FactorCaliber.CURRENT, /*quoteUnits=*/ null);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var ex = assertThrows(IllegalStateException.class,
            () -> svc.precomputeIncremental(LocalDate.of(1990, 1, 21), LocalDate.of(1990, 1, 31)));
        assertTrue(ex.getMessage().contains("成交额单位未确认"), ex.getMessage());
        assertEquals(0, store.truncateCalls, "口径未确认不得写任何东西");
    }

    /** 先抢锁再清库：并发时后到者不能先把正在运行那批依赖的数据清空。 */
    @Test
    void concurrentFullPrecomputeDoesNotTruncateFirst() throws Exception {
        var store = new FakeStore(null);
        var caliber = new FakeCaliber(FactorCaliber.STALE_AMOUNT_WAN);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var running = new PrecomputeJobProgress(null);
        running.claim("预计算");
        try {
            var ex = assertThrows(IllegalStateException.class,
                () -> svc.precomputeAll(LocalDate.of(1990, 1, 1), LocalDate.of(1990, 1, 31)));
            assertTrue(ex.getMessage().contains("正在运行中"), ex.getMessage());
            assertEquals(0, store.truncateCalls, "抢锁失败不得先清库");
            assertEquals(FactorCaliber.STALE_AMOUNT_WAN, caliber.factorValue);
        } finally {
            running.finish();
        }
        assertFalse(FactorPrecomputeService.isRunning());
    }

    @Test
    void currentCaliberUpToDateDoesNotRecompute() throws Exception {
        var store = new FakeStore(LocalDate.of(1990, 1, 31));
        var caliber = new FakeCaliber(FactorCaliber.CURRENT);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var r = svc.sync();

        assertFalse(r.synced(), r.message());
        assertTrue(r.message().contains("已是最新"), r.message());
        assertEquals(0, store.truncateCalls);
        assertEquals(FactorCaliber.CURRENT, caliber.factorValue);
    }

    @Test
    void currentCaliberWithGapRunsIncrementalWithoutTruncate() throws Exception {
        var store = new FakeStore(LocalDate.of(1990, 1, 20));
        var caliber = new FakeCaliber(FactorCaliber.CURRENT);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var r = svc.sync();

        assertTrue(r.synced(), r.message());
        assertEquals(LocalDate.of(1990, 1, 21), r.from());
        assertEquals(LocalDate.of(1990, 1, 31), r.to());
        assertEquals("同步完成", r.message());
        assertEquals(0, store.truncateCalls, "增量不得清库");
        assertFalse(FactorPrecomputeService.isRunning(), "运行锁必须释放");
    }

    @Test
    void runningJobBlocksDuplicateFullRecompute() throws Exception {
        var store = new FakeStore(null);
        var caliber = new FakeCaliber(FactorCaliber.STALE_AMOUNT_WAN);
        var svc = service(store, caliber, LocalDate.of(1990, 1, 31));

        var running = new PrecomputeJobProgress(null);
        running.claim("预计算");
        try {
            var r = svc.sync();

            assertFalse(r.synced(), r.message());
            assertTrue(r.message().contains("进行中"), r.message());
            assertEquals(0, store.truncateCalls, "不得重复启动全量重算");
            assertEquals(FactorCaliber.STALE_AMOUNT_WAN, caliber.factorValue);
        } finally {
            running.finish();
        }
        assertFalse(FactorPrecomputeService.isRunning());
    }
}
