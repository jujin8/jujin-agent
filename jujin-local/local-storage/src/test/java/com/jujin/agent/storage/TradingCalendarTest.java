package com.jujin.agent.storage;

import com.jujin.agent.config.TradingCalendar;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for TradingCalendar — weekend/holiday adjustment logic.
 */
class TradingCalendarTest {

    @Test
    void testWeekendDetection() {
        // 2026-07-04 is Saturday
        var saturday = LocalDate.of(2026, 7, 4);
        assertFalse(TradingCalendar.isTradingDay(saturday, Market.CN));
        assertFalse(TradingCalendar.isTradingDay(saturday, Market.US));
        assertFalse(TradingCalendar.isTradingDay(saturday, Market.HK));

        // 2026-07-05 is Sunday
        var sunday = LocalDate.of(2026, 7, 5);
        assertFalse(TradingCalendar.isTradingDay(sunday, Market.CN));
        assertFalse(TradingCalendar.isTradingDay(sunday, Market.US));
        assertFalse(TradingCalendar.isTradingDay(sunday, Market.HK));
    }

    @Test
    void testCNHolidays() {
        // 2026-10-01 is CN National Day
        var nationalDay = LocalDate.of(2026, 10, 1);
        assertFalse(TradingCalendar.isTradingDay(nationalDay, Market.CN));
        assertTrue(TradingCalendar.isTradingDay(nationalDay, Market.US)); // not a US holiday

        // 2026-02-17 is CN Spring Festival
        var springFestival = LocalDate.of(2026, 2, 17);
        assertFalse(TradingCalendar.isTradingDay(springFestival, Market.CN));
    }

    /**
     * 2018–2020 假期表：为把回测起点前推到 2018 而补。
     *
     * <p>期望值不是手抄公告，而是从 {@code 000300} 指数 K 线反推的（这些工作日没有 bar）——
     * 同一份数据也核对过 bars 表在这些日期上没有记录。漏一天的后果是因子表多一行垃圾日期，
     * 而回测随后会向快照库要那一天的数据并硬失败。
     */
    @Test
    void testCNHolidays2018To2020() {
        var holidays = java.util.List.of(
            // 2018
            LocalDate.of(2018, 1, 1), LocalDate.of(2018, 2, 15), LocalDate.of(2018, 2, 19),
            LocalDate.of(2018, 4, 30), LocalDate.of(2018, 10, 2), LocalDate.of(2018, 12, 31),
            // 2019
            LocalDate.of(2019, 1, 1), LocalDate.of(2019, 2, 4), LocalDate.of(2019, 5, 2),
            LocalDate.of(2019, 9, 13), LocalDate.of(2019, 10, 7),
            // 2020（春节延长至 1/31）
            LocalDate.of(2020, 1, 1), LocalDate.of(2020, 1, 24), LocalDate.of(2020, 1, 31),
            LocalDate.of(2020, 4, 6), LocalDate.of(2020, 10, 8));
        for (var d : holidays) {
            assertFalse(TradingCalendar.isTradingDay(d, Market.CN), "应休市: " + d);
            assertTrue(TradingCalendar.isExplicitHoliday(d, Market.CN), "应命中显式假日表: " + d);
        }
        // 反例：这些是真交易日，别被误杀
        for (var d : java.util.List.of(
            LocalDate.of(2018, 2, 14), LocalDate.of(2018, 10, 8),
            LocalDate.of(2019, 2, 11), LocalDate.of(2020, 2, 3),
            LocalDate.of(2020, 10, 9))) {
            assertTrue(TradingCalendar.isTradingDay(d, Market.CN), "应开市: " + d);
            assertFalse(TradingCalendar.isExplicitHoliday(d, Market.CN), "不应命中假日表: " + d);
        }
    }

    @Test
    void testCNHolidayMakeupEdges() {
        // 调休边缘工作日（周五/周一）曾遗漏，致回测向快照库要节假日数据硬失败。
        // 2024 春节：除夕(五)与节后周五休市
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2024, 2, 9), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2024, 2, 16), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2024, 2, 19), Market.CN));
        // 2024 国庆最后一天（周一）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2024, 10, 7), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2024, 10, 8), Market.CN));
        // 2025 五一最后一天（周一）与国庆中秋连休尾巴（二/三）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 5, 5), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 10, 7), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 10, 8), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2025, 10, 9), Market.CN));
        // 2025 春节后段（周一/二，旧表止于周日）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 2, 3), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2025, 2, 4), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2025, 2, 5), Market.CN));
        // 2022 国庆（整年曾缺失）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2022, 10, 3), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2022, 10, 7), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2022, 10, 10), Market.CN));
        // 2022 春节周三（旧表跳过）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2022, 2, 2), Market.CN));
        // 2026 五一连休与中秋
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 5, 4), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 5, 5), Market.CN));
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 5, 6), Market.CN));
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 9, 25), Market.CN));
    }

    @Test
    void testCnCalendar2021And2026Fixes() {
        // 2021 整年曾缺失 → 预计算把 18 个休市日当交易日（写入节假日因子行）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2021, 1, 1), Market.CN), "2021 元旦");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2021, 2, 12), Market.CN), "2021 春节");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2021, 5, 3), Market.CN), "2021 五一");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2021, 9, 20), Market.CN), "2021 中秋");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2021, 10, 7), Market.CN), "2021 国庆尾");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2021, 10, 8), Market.CN), "2021-10-08 开市");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2021, 6, 15), Market.CN), "2021-06-15 开市");
        // 2026 春节连休尾（周一，旧表遗漏）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 2, 23), Market.CN), "2026 春节尾");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 2, 24), Market.CN), "2026-02-24 开市");
        // 2026 清明后周二开市（旧表误标为休市 → 回测跳日）
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 4, 6), Market.CN), "2026 清明补休");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2026, 4, 7), Market.CN), "2026-04-07 开市（指数可证）");
    }

    @Test
    void testExplicitHolidayApi() {
        assertTrue(TradingCalendar.isExplicitHoliday(LocalDate.of(2024, 4, 4), Market.CN), "清明");
        assertTrue(TradingCalendar.isExplicitHoliday(LocalDate.of(2021, 10, 4), Market.CN), "2021 国庆");
        assertFalse(TradingCalendar.isExplicitHoliday(LocalDate.of(2024, 4, 3), Market.CN), "开市日");
        // 2016 已补表（2016-2018 样本外回测需要），表外年份改用 2015。
        assertFalse(TradingCalendar.isExplicitHoliday(LocalDate.of(2015, 2, 19), Market.CN),
            "表外年份（不误杀）");
        assertFalse(TradingCalendar.isExplicitHoliday(null, Market.CN));
    }

    @Test
    void testCnCalendar2016And2017Fixes() {
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2016, 2, 8), Market.CN), "2016 春节");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2017, 1, 27), Market.CN), "2017 春节");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2016, 10, 3), Market.CN), "2016 国庆");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2016, 2, 15), Market.CN), "2016-02-15 开市");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2017, 2, 3), Market.CN), "2017-02-03 开市");
    }

    @Test
    void testUSHolidays() {
        // 2026-07-04 is US Independence Day (but also Saturday)
        var july4 = LocalDate.of(2026, 7, 4);
        assertFalse(TradingCalendar.isTradingDay(july4, Market.US));

        // 2026-12-25 is US Christmas
        var christmas = LocalDate.of(2026, 12, 25);
        assertFalse(TradingCalendar.isTradingDay(christmas, Market.US));
    }

    @Test
    void testAdjustToLastTradingDay_Weekend() {
        // 2026-07-05 (Sunday) should adjust to 2026-07-03 (Friday)
        var sunday = LocalDate.of(2026, 7, 5);
        var adjusted = TradingCalendar.adjustToLastTradingDay(sunday, Market.CN);
        assertEquals(LocalDate.of(2026, 7, 3), adjusted);
    }

    @Test
    void testAdjustToLastTradingDay_Holiday() {
        // 2026-10-01 (CN National Day, Thursday) should adjust to 2026-09-30 (Wed)
        var nationalDay = LocalDate.of(2026, 10, 1);
        var adjusted = TradingCalendar.adjustToLastTradingDay(nationalDay, Market.CN);
        assertEquals(LocalDate.of(2026, 9, 30), adjusted);
    }

    @Test
    void testAdjustToLastTradingDay_AlreadyValid() {
        // 2026-07-06 (Monday) is a trading day
        var monday = LocalDate.of(2026, 7, 6);
        var adjusted = TradingCalendar.adjustToLastTradingDay(monday, Market.CN);
        assertEquals(monday, adjusted); // no change
    }

    @Test
    void testAdjustToNextTradingDay_Weekend() {
        // 2026-07-04 (Saturday) should adjust to 2026-07-06 (Monday)
        var saturday = LocalDate.of(2026, 7, 4);
        var adjusted = TradingCalendar.adjustToNextTradingDay(saturday, Market.US);
        assertEquals(LocalDate.of(2026, 7, 6), adjusted);
    }

    @Test
    void testAdjustToNextTradingDay_Holiday() {
        // 2026-10-01 (CN National Day) should adjust to next trading day
        // 国庆连休 2026-10-01 ~ 2026-10-07（10-07 为连休最后一天，指数 K 线显示 10-08 复市）
        var nationalDay = LocalDate.of(2026, 10, 1);
        var adjusted = TradingCalendar.adjustToNextTradingDay(nationalDay, Market.CN);
        assertEquals(LocalDate.of(2026, 10, 8), adjusted);
    }

    @Test
    void testNullSafety() {
        assertFalse(TradingCalendar.isTradingDay(null, Market.CN));
        assertNull(TradingCalendar.adjustToLastTradingDay(null, Market.CN));
        assertNull(TradingCalendar.adjustToNextTradingDay(null, Market.US));
    }
    @org.junit.jupiter.api.Test
    void testCnLunarFestivals2028_2029() {
        // 农历天文历法精确换算：2028 端午 5/28、2028 中秋 10/3（与国庆重叠）、
        // 2029 端午 6/16、2029 中秋 9/22 — 均应为 CN 休市日
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2028, 5, 28), Market.CN), "2028 端午");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2028, 10, 3), Market.CN), "2028 中秋(国庆)");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2029, 6, 16), Market.CN), "2029 端午");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2029, 9, 22), Market.CN), "2029 中秋");
        assertTrue(TradingCalendar.isTradingDay(LocalDate.of(2029, 6, 18), Market.CN), "2029-06-18 应开市");
    }

    @org.junit.jupiter.api.Test
    void testUsHolidaysIncludeThanksgivingAndLabor() {
        // 规则生成假日（修复前 US 每年仅 3 个假日）— 2026 感恩节 11/26、劳动节 9/7
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 11, 26), Market.US), "2026 感恩节");
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 9, 7), Market.US), "2026 劳动节");
        // 周六顺延规则：2026-07-04 是周六 → 周五 7/3 休市
        assertFalse(TradingCalendar.isTradingDay(LocalDate.of(2026, 7, 3), Market.US), "独立日顺延");
    }

}
