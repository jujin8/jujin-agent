package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.TradingCalendar;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.KLineBar;
import com.jujin.agent.storage.model.KlinePeriod;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KlineStoreTest {

    @TempDir
    Path tempDir;

    private KlineStore store;
    private static final String CODE = "600519";

    @BeforeEach
    void setUp() {
        store = new KlineStore(tempDir);
    }

    private static KlineStore.Bar bar(String date, double close) {
        return new KlineStore.Bar(LocalDate.parse(date),
            BigDecimal.valueOf(close), BigDecimal.valueOf(close),
            BigDecimal.valueOf(close), BigDecimal.valueOf(close), 1000L, BigDecimal.ZERO);
    }

    private static List<KlineStore.Bar> bars(String start, int count) {
        var startDate = LocalDate.parse(start);
        var list = new ArrayList<KlineStore.Bar>();
        var d = startDate;
        while (list.size() < count) {
            // 交易日序列（质量闸拒绝周末 bar 与 CN 显式假日 bar）
            if (d.getDayOfWeek().getValue() < 6
                    && !com.jujin.agent.config.TradingCalendar.isExplicitHoliday(d, Market.CN))
                list.add(bar(d.toString(), 10 + list.size()));
            d = d.plusDays(1);
        }
        return list;
    }

    /**
     * 追加尾部：写入返回条数、合并后总数、末根日期。
     *
     * <p>原断言比较的是 **文件字节数**（`sizeAfterFirst + 3 × RECORD_SIZE`）——
     * 那是二进制实现的内部细节。换 SQLite 后等价的行为断言是"总数与末日期"，
     * 断言实现细节会让每次换存储都要改测试，而不是改代码。
     */
    @Test
    void appendingTailKeepsAllBars() {
        assertEquals(10, store.upsert(bars("2024-07-01", 10), CODE, Market.CN));
        assertEquals(13, store.upsert(bars("2024-07-15", 3), CODE, Market.CN));

        var all = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 7, 1), LocalDate.of(2024, 7, 31));
        assertEquals(13, all.size());
        assertEquals(LocalDate.of(2024, 7, 17), all.get(all.size() - 1).date());
    }

    @Test
    void backfillRewritesWithoutDuplicates() {
        store.upsert(bars("2024-07-01", 10), CODE, Market.CN);
        // 回填：中间日期覆盖 + 尾部新日期
        var mixed = List.of(bar("2024-07-08", 99.0), bar("2024-07-15", 25.0));
        store.upsert(mixed, CODE, Market.CN);

        var all = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 7, 1), LocalDate.of(2024, 7, 31));
        // 10 条初始 + 1 条新增(07-15)；07-08 是覆盖不是新增
        assertEquals(11, all.size());
        var byDate = all.stream().collect(java.util.stream.Collectors.toMap(
            KLineBar::date, b -> b.close().doubleValue()));
        assertEquals(99.0, byDate.get(LocalDate.parse("2024-07-08")));
        assertEquals(25.0, byDate.get(LocalDate.parse("2024-07-15")));
    }

    @Test
    void unsortedInputIsSortedOnWrite() {
        var unsorted = List.of(bar("2024-07-03", 3), bar("2024-07-01", 1), bar("2024-07-02", 2));
        store.upsert(unsorted, CODE, Market.CN);
        var all = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 7, 1), LocalDate.of(2024, 7, 10));
        assertEquals(3, all.size());
        assertEquals(1.0, all.get(0).close().doubleValue());
        assertEquals(3.0, all.get(2).close().doubleValue());
    }

    @Test
    void concurrentUpsertsDoNotLoseData() throws Exception {
        int threads = 4;
        int perThread = 50;
        var latch = new CountDownLatch(threads);
        var executor = Executors.newFixedThreadPool(threads);
        try {
            for (int t = 0; t < threads; t++) {
                int base = t * perThread;
                executor.submit(() -> {
                    int tt = base / perThread;
                    try {
                        // 4 线程各自独立月份段（2/5/8/11 月），日期集互不重叠
                        var day = LocalDate.of(2024, 2 + tt * 3, 1);
                        for (int i = 0; i < perThread; i++) {
                            while (day.getDayOfWeek().getValue() >= 6
                                    || com.jujin.agent.config.TradingCalendar.isExplicitHoliday(day, Market.CN))
                                day = day.plusDays(1);
                            store.upsert(List.of(bar(day.toString(), base + i)), CODE, Market.CN);
                            day = day.plusDays(1);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            assertTrue(latch.await(30, TimeUnit.SECONDS), "concurrent upserts timed out");
        } finally {
            executor.shutdownNow();
        }

        // 4 线程 × 50 条，日期互不重叠（2024-02-01 起 200 天） — 全部应保留且无重复
        var all = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2024, 2, 1), LocalDate.of(2025, 9, 1));
        // 4 线程 × 50 条，日期互不重叠 — 全部应保留且无重复
        assertEquals(threads * perThread, all.size());
        var dates = all.stream().map(com.jujin.agent.storage.KLineBar::date).toList();
        assertEquals(all.size(), dates.stream().distinct().count());
    }

    @Test
    void weeklyAndMonthlyPeriodsAppendIndependently() {
        store.upsert(bars("2024-01-01", 5), CODE, Market.CN, KlinePeriod.WEEKLY);
        store.upsert(bars("2024-01-01", 3), CODE, Market.CN, KlinePeriod.MONTHLY);
        assertEquals(5, store.recordCount(CODE, Market.CN, KlinePeriod.WEEKLY));
        assertEquals(3, store.recordCount(CODE, Market.CN, KlinePeriod.MONTHLY));
        // 周/月/日必须互不覆盖 —— 原断言靠三个独立 .bin 文件保证；
        // 现在靠主键里的 period 列，所以直接断言"日线仍为空"才是等价的行为断言
        assertEquals(0, store.recordCount(CODE, Market.CN, KlinePeriod.DAILY),
            "写周/月线不得污染日线");
    }

    @Test
    void forwardAdjustUsesLatestBarFactorAndBaselineOne() {
        var adj = new AdjFactorStore(tempDir);
        store.upsert(List.of(bar("2024-07-01", 10.0), bar("2024-07-10", 12.0)), CODE, Market.CN);
        adj.save(CODE, Market.CN, List.of(
            new com.jujin.agent.storage.port.FactorPoint(LocalDate.parse("2024-07-05"), 1.2),
            new com.jujin.agent.storage.port.FactorPoint(LocalDate.parse("2024-07-20"), 1.5)));

        var adjusted = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.parse("2024-07-01"), LocalDate.parse("2024-07-10"));

        assertEquals(2, adjusted.size());
        // 07-01 早于首个因子点：基准因子为 1.0；归一化到最新 bar（07-10）有效因子 1.2。
        assertEquals(10.0 / 1.2, adjusted.get(0).close().doubleValue(), 1e-9,
            "首个变化点之前不能直接套用首个因子，未来因子点也不能提前缩放");
        assertEquals(12.0, adjusted.get(1).close().doubleValue(), 1e-9);
    }

    @Test
    void detectGaps_reportsMissingTradingDays() {
        // 2024-05-06(周一) 起连续 4 个交易日
        for (String d : List.of("2024-05-06", "2024-05-07", "2024-05-08", "2024-05-09")) {
            store.upsert(bars(d, 1), CODE, Market.CN);
        }
        // 05-13(周一) 续上 — 中间缺 05-10(周五) 1 个交易日，容差 5 内不报
        store.upsert(bars("2024-05-13", 1), CODE, Market.CN);
        store.upsert(bars("2024-05-14", 1), CODE, Market.CN);
        assertTrue(store.detectGaps(CODE, Market.CN, KlinePeriod.DAILY, 5).isEmpty());
        // 容差语义：缺失 ≤ tolerance 允许（短停牌）；容差 0 才报这 1 天
        assertTrue(store.detectGaps(CODE, Market.CN, KlinePeriod.DAILY, 1).isEmpty());
        assertEquals(1, store.detectGaps(CODE, Market.CN, KlinePeriod.DAILY, 0).size());

        // 大缺口：05-14 后直接跳 06-03 — 缺 15 个工作日，超容差 → 报出缺失交易日
        store.upsert(bars("2024-06-03", 1), CODE, Market.CN);
        var gaps = store.detectGaps(CODE, Market.CN, KlinePeriod.DAILY, 5);
        assertFalse(gaps.isEmpty());
        assertTrue(gaps.contains(LocalDate.parse("2024-05-15")));
        // 周末不应出现在缺口里（05-18/19 是周末）
        assertFalse(gaps.contains(LocalDate.parse("2024-05-18")));
    }

    @Test
    void upsert_insertsMissingMiddleDates() {
        // 先写 07-01 ~ 07-12，再以 99 覆盖中间日期 07-08 ~ 07-10（慢路径合并重写）
        store.upsert(bars("2024-07-01", 10), CODE, Market.CN);
        store.upsert(List.of(
            bar("2024-07-08", 99), bar("2024-07-09", 99), bar("2024-07-10", 99)), CODE, Market.CN);

        var all = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.parse("2024-07-01"), LocalDate.parse("2024-07-12"));
        assertEquals(10, all.size(), "中间覆盖后总数不变（10 个交易日）");
        // 中间日期已更新且值正确（同日期去重保留传入的）
        var byDate = all.stream().collect(java.util.stream.Collectors.toMap(
            KLineBar::date, b -> b.close().intValue()));
        assertEquals(99, byDate.get(LocalDate.parse("2024-07-08")));
        assertEquals(99, byDate.get(LocalDate.parse("2024-07-09")));
        assertEquals(99, byDate.get(LocalDate.parse("2024-07-10")));
        // 顺序保持升序
        for (int i = 1; i < all.size(); i++) {
            assertTrue(!all.get(i).date().isBefore(all.get(i - 1).date()));
        }
    }
    /** 616 字节歧义：14 条 V1（44B）与 11 条 V2（56B）同尺寸 — 按内容判别（回归防护）。 */
    @org.junit.jupiter.api.Test
    void detectRecordSizeDisambiguates616ByteAmbiguity() throws Exception {
        var v2Bars = bars("2026-01-01", 11);
        store.upsert(v2Bars, CODE, com.jujin.agent.storage.Market.CN, KlinePeriod.DAILY);
        var readBack = store.query(CODE, com.jujin.agent.storage.Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2020, 1, 1), LocalDate.of(2030, 1, 1));
        assertEquals(11, readBack.size(), "616B V2 文件应完整读出 11 条");
        assertEquals(11, store.count(CODE, com.jujin.agent.storage.Market.CN, KlinePeriod.DAILY));
    }

    /** sanitize 节假日硬闸：CN 显式休市日的 bar 写入即丢弃（K 线污染修复的回归防护）。 */
    @Test
    void sanitizeDropsCnHolidayBars() {
        // 2024-02-09 除夕（周五休市）、2024-10-01 国庆（周二休市）、2021-05-03 五一（周一休市）
        var bars = List.of(
            bar("2024-02-08", 25.80),   // 节前最后交易日 — 保留
            bar("2024-02-09", 25.40),   // 除夕 — 丢弃
            bar("2024-10-01", 9.99),    // 国庆 — 丢弃
            bar("2021-05-03", 12.34));  // 2021 五一（补表前会被当交易日）— 丢弃
        store.upsert(bars, CODE, Market.CN);
        var readBack = store.query(CODE, Market.CN, KlinePeriod.DAILY,
            LocalDate.of(2021, 1, 1), LocalDate.of(2024, 12, 31));
        assertEquals(1, readBack.size(), "三个休市日 bar 应被 sanitize 丢弃");
        assertEquals(LocalDate.of(2024, 2, 8), readBack.get(0).date());
    }

    /** 周/月线累计成交量上限按周期放大：高成交股票的聚合 bar 不应被单日闸静默丢弃。 */
    @Test
    void sanitizeScalesVolumeCapByPeriod() {
        var bigVolume = BigDecimal.ZERO;
        var weekly = new KlineStore.Bar(LocalDate.of(2026, 6, 26),
            BigDecimal.valueOf(10), BigDecimal.valueOf(11), BigDecimal.valueOf(9),
            BigDecimal.valueOf(10.5), 300_000_000L, bigVolume);   // 单日闸(1e8)超标、周线闸(6e8)内
        store.upsert(List.of(weekly), CODE, Market.CN, KlinePeriod.WEEKLY);
        assertEquals(1, store.recordCount(CODE, Market.CN, KlinePeriod.WEEKLY),
            "周线累计量 3e8 不应被丢弃");

        var monthly = new KlineStore.Bar(LocalDate.of(2026, 6, 30),
            BigDecimal.valueOf(10), BigDecimal.valueOf(11), BigDecimal.valueOf(9),
            BigDecimal.valueOf(10.5), 1_500_000_000L, bigVolume); // 月线闸(2.6e9)内
        store.upsert(List.of(monthly), CODE, Market.CN, KlinePeriod.MONTHLY);
        assertEquals(1, store.recordCount(CODE, Market.CN, KlinePeriod.MONTHLY),
            "月线累计量 1.5e9 不应被丢弃");

        // 同量级的"日线"仍被单日闸丢弃（闸门本身不放松）
        var dailyGarbage = new KlineStore.Bar(LocalDate.of(2026, 6, 25),
            BigDecimal.valueOf(10), BigDecimal.valueOf(11), BigDecimal.valueOf(9),
            BigDecimal.valueOf(10.5), 300_000_000L, bigVolume);
        store.upsert(List.of(dailyGarbage), CODE, Market.CN, KlinePeriod.DAILY);
        assertEquals(0, store.count(CODE, Market.CN, KlinePeriod.DAILY),
            "单日 3e8 超 CN 日线闸应被丢弃");
    }

    /** sanitize 成交量闸门按市场区分：US 日成交 >1 亿股不丢弃（回归防护）。 */
    @org.junit.jupiter.api.Test
    void sanitizeKeepsHighVolumeUsBars() throws Exception {
        var big = new KlineStore.Bar(LocalDate.of(2026, 8, 10),
            BigDecimal.valueOf(10), BigDecimal.valueOf(11),
            BigDecimal.valueOf(9), BigDecimal.valueOf(10.5), 250_000_000L, BigDecimal.ZERO);
        var small = new KlineStore.Bar(LocalDate.of(2026, 8, 11),
            BigDecimal.valueOf(10), BigDecimal.valueOf(11),
            BigDecimal.valueOf(9), BigDecimal.valueOf(10.5), 5_000_000L, BigDecimal.ZERO);
        store.upsert(List.of(big, small), "AAPL", com.jujin.agent.storage.Market.US, KlinePeriod.DAILY);
        var readBack = store.query("AAPL", com.jujin.agent.storage.Market.US, KlinePeriod.DAILY,
            LocalDate.of(2026, 8, 1), LocalDate.of(2026, 8, 31));
        assertEquals(2, readBack.size(), "美股 2.5 亿股 bar 不应被 sanitize 丢弃");
    }

}
