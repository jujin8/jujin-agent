package com.jujin.agent.config;

import com.jujin.agent.storage.Market;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

/**
 * Trading calendar — adjusts dates to last trading day.
 *
 * <p>Handles weekends and common holidays for CN/US/HK markets.
 * For CN market, holidays are statically defined (major holidays only).
 * For US/HK, weekends are excluded; full holiday calendar TBD.
 */
public final class TradingCalendar {

    private static final Logger LOG = LoggerFactory.getLogger(TradingCalendar.class);

    // CN major holidays (2018-2029) — 春节/国庆/五一/清明/端午/中秋/元旦
    // 以交易所实际休市（仅工作日）为准编表；调休上班的周末股市本就不开市，无需列入。
    // 缺表会把长假误判为交易日 → 回测向快照库要节假日数据而硬失败，望谨慎增补。
    // 2026-10-19 修复：补 2021 整年（预计算起点 2021-01-01 曾把 18 个休市日当交易日写入因子行）；
    //   补 2026-02-23（春节连休尾，周一）；删 2026-04-07（指数 K 线实证为交易日，旧表误标休市致回测跳日）。
    private static final Set<LocalDate> CN_HOLIDAYS = Set.of(
        // 2016–2017：为 2016-2018 样本外回测补。与 2018+ 同法——用 000905 指数 K 线反推：
        // 这 33 个工作日没有 bar ⇒ 交易所休市（缺表会把春节等长假误判为交易日，回测向快照库
        // 要节假日数据而硬失败）。
        // 2016（17 天）
        LocalDate.of(2016, 1, 1),
        LocalDate.of(2016, 2, 8), LocalDate.of(2016, 2, 9), LocalDate.of(2016, 2, 10),
        LocalDate.of(2016, 2, 11), LocalDate.of(2016, 2, 12),   // 春节
        LocalDate.of(2016, 4, 4),                               // 清明
        LocalDate.of(2016, 5, 2),                               // 五一
        LocalDate.of(2016, 6, 9), LocalDate.of(2016, 6, 10),    // 端午
        LocalDate.of(2016, 9, 15), LocalDate.of(2016, 9, 16),   // 中秋
        LocalDate.of(2016, 10, 3), LocalDate.of(2016, 10, 4), LocalDate.of(2016, 10, 5),
        LocalDate.of(2016, 10, 6), LocalDate.of(2016, 10, 7),   // 国庆
        // 2017（16 天）
        LocalDate.of(2017, 1, 2),
        LocalDate.of(2017, 1, 27), LocalDate.of(2017, 1, 30), LocalDate.of(2017, 1, 31),
        LocalDate.of(2017, 2, 1), LocalDate.of(2017, 2, 2),     // 春节
        LocalDate.of(2017, 4, 3), LocalDate.of(2017, 4, 4),     // 清明
        LocalDate.of(2017, 5, 1),                               // 五一
        LocalDate.of(2017, 5, 29), LocalDate.of(2017, 5, 30),   // 端午
        LocalDate.of(2017, 10, 2), LocalDate.of(2017, 10, 3), LocalDate.of(2017, 10, 4),
        LocalDate.of(2017, 10, 5), LocalDate.of(2017, 10, 6),   // 国庆

        // 2018–2020：为把因子/技术指标的回测起点前推到 2018-01-01 而补。
        // **来源不是手抄公告，而是指数 K 线反推**：000300 在这些工作日没有 bar ⇒ 交易所休市；
        // 同时反向核对过 bars 表在这 53 个日期上一条记录都没有（数据本身是干净的）。
        // 2018（18 天）
        LocalDate.of(2018, 1, 1),   // 元旦
        LocalDate.of(2018, 2, 15), LocalDate.of(2018, 2, 16),   // 春节
        LocalDate.of(2018, 2, 19), LocalDate.of(2018, 2, 20), LocalDate.of(2018, 2, 21),
        LocalDate.of(2018, 4, 5), LocalDate.of(2018, 4, 6),     // 清明
        LocalDate.of(2018, 4, 30), LocalDate.of(2018, 5, 1),    // 五一
        LocalDate.of(2018, 6, 18),                              // 端午
        LocalDate.of(2018, 9, 24),                              // 中秋
        LocalDate.of(2018, 10, 1), LocalDate.of(2018, 10, 2), LocalDate.of(2018, 10, 3),
        LocalDate.of(2018, 10, 4), LocalDate.of(2018, 10, 5),   // 国庆
        LocalDate.of(2018, 12, 31),                             // 元旦前一日（周一休市）
        // 2019（18 天）
        LocalDate.of(2019, 1, 1),
        LocalDate.of(2019, 2, 4), LocalDate.of(2019, 2, 5), LocalDate.of(2019, 2, 6),
        LocalDate.of(2019, 2, 7), LocalDate.of(2019, 2, 8),     // 春节
        LocalDate.of(2019, 4, 5),                               // 清明
        LocalDate.of(2019, 5, 1), LocalDate.of(2019, 5, 2), LocalDate.of(2019, 5, 3),
        LocalDate.of(2019, 6, 7),                               // 端午
        LocalDate.of(2019, 9, 13),                              // 中秋
        LocalDate.of(2019, 10, 1), LocalDate.of(2019, 10, 2), LocalDate.of(2019, 10, 3),
        LocalDate.of(2019, 10, 4), LocalDate.of(2019, 10, 7),   // 国庆
        // 2020（17 天；春节因疫情延长至 1/31，2/3 才复市）
        LocalDate.of(2020, 1, 1),
        LocalDate.of(2020, 1, 24), LocalDate.of(2020, 1, 27), LocalDate.of(2020, 1, 28),
        LocalDate.of(2020, 1, 29), LocalDate.of(2020, 1, 30), LocalDate.of(2020, 1, 31),
        LocalDate.of(2020, 4, 6),                               // 清明
        LocalDate.of(2020, 5, 1), LocalDate.of(2020, 5, 4), LocalDate.of(2020, 5, 5),
        LocalDate.of(2020, 6, 25), LocalDate.of(2020, 6, 26),   // 端午
        LocalDate.of(2020, 10, 1), LocalDate.of(2020, 10, 2),
        LocalDate.of(2020, 10, 5), LocalDate.of(2020, 10, 6), LocalDate.of(2020, 10, 7),
        LocalDate.of(2020, 10, 8),                              // 国庆+中秋

        // 2021（预计算起点 2021-01-01 落在本年内，缺失会把休市日当交易日）
        LocalDate.of(2021, 1, 1),   // 元旦（周五）
        LocalDate.of(2021, 2, 11), LocalDate.of(2021, 2, 12),   // 春节
        LocalDate.of(2021, 2, 15), LocalDate.of(2021, 2, 16), LocalDate.of(2021, 2, 17),
        LocalDate.of(2021, 4, 5),   // 清明（周一）
        LocalDate.of(2021, 5, 3), LocalDate.of(2021, 5, 4), LocalDate.of(2021, 5, 5),    // 五一
        LocalDate.of(2021, 6, 14),  // 端午（周一）
        LocalDate.of(2021, 9, 20), LocalDate.of(2021, 9, 21),   // 中秋（周一/二）
        LocalDate.of(2021, 10, 1),  // 国庆（周五）
        LocalDate.of(2021, 10, 4), LocalDate.of(2021, 10, 5), LocalDate.of(2021, 10, 6),
        LocalDate.of(2021, 10, 7),

        // 2022（回测起点 2022-10 落在本年内，缺失整年会导致 2022-10-03 等硬失败）
        LocalDate.of(2022, 1, 3),   // 元旦（1/1 周六补休）
        LocalDate.of(2022, 1, 31), LocalDate.of(2022, 2, 1), LocalDate.of(2022, 2, 2),  // 春节
        LocalDate.of(2022, 2, 3), LocalDate.of(2022, 2, 4),
        LocalDate.of(2022, 4, 4), LocalDate.of(2022, 4, 5),   // 清明
        LocalDate.of(2022, 5, 2), LocalDate.of(2022, 5, 3), LocalDate.of(2022, 5, 4),    // 五一
        LocalDate.of(2022, 6, 3),   // 端午
        LocalDate.of(2022, 9, 12),  // 中秋（9/10 周六补休）
        LocalDate.of(2022, 10, 3), LocalDate.of(2022, 10, 4), LocalDate.of(2022, 10, 5), // 国庆
        LocalDate.of(2022, 10, 6), LocalDate.of(2022, 10, 7),
        // 2023（补全：缺口检测按交易日历对比，缺表会把长假误报为数据缺口）
        LocalDate.of(2023, 1, 2),   // 元旦（1/1 周日补休）
        LocalDate.of(2023, 1, 23), LocalDate.of(2023, 1, 24), LocalDate.of(2023, 1, 25), // 春节
        LocalDate.of(2023, 1, 26), LocalDate.of(2023, 1, 27),
        LocalDate.of(2023, 4, 5),   // 清明
        LocalDate.of(2023, 5, 1), LocalDate.of(2023, 5, 2), LocalDate.of(2023, 5, 3),    // 五一
        LocalDate.of(2023, 6, 22), LocalDate.of(2023, 6, 23), LocalDate.of(2023, 6, 24), // 端午
        LocalDate.of(2023, 9, 29), LocalDate.of(2023, 10, 2), LocalDate.of(2023, 10, 3), // 中秋+国庆
        LocalDate.of(2023, 10, 4), LocalDate.of(2023, 10, 5), LocalDate.of(2023, 10, 6),

        // 2024
        LocalDate.of(2024, 1, 1),   // 元旦
        LocalDate.of(2024, 2, 9),   // 除夕（周五休市，旧表遗漏致回测硬失败）
        LocalDate.of(2024, 2, 10), LocalDate.of(2024, 2, 11), LocalDate.of(2024, 2, 12), // 春节
        LocalDate.of(2024, 2, 13), LocalDate.of(2024, 2, 14), LocalDate.of(2024, 2, 15),
        LocalDate.of(2024, 2, 16),  // 春节最后一天（周五休市，旧表遗漏）
        LocalDate.of(2024, 4, 4), LocalDate.of(2024, 4, 5), LocalDate.of(2024, 4, 6),     // 清明
        LocalDate.of(2024, 5, 1), LocalDate.of(2024, 5, 2), LocalDate.of(2024, 5, 3),     // 五一
        LocalDate.of(2024, 6, 10),  // 端午
        LocalDate.of(2024, 9, 15), LocalDate.of(2024, 9, 16), LocalDate.of(2024, 9, 17),  // 中秋
        LocalDate.of(2024, 10, 1), LocalDate.of(2024, 10, 2), LocalDate.of(2024, 10, 3), // 国庆
        LocalDate.of(2024, 10, 4), LocalDate.of(2024, 10, 5), LocalDate.of(2024, 10, 6),
        LocalDate.of(2024, 10, 7),  // 国庆最后一天（周一休市，旧表遗漏）

        // 2025
        LocalDate.of(2025, 1, 1),   // 元旦
        LocalDate.of(2025, 1, 28), LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30), // 春节
        LocalDate.of(2025, 1, 31), LocalDate.of(2025, 2, 3), LocalDate.of(2025, 2, 4),
        LocalDate.of(2025, 4, 4), LocalDate.of(2025, 4, 5), LocalDate.of(2025, 4, 6),     // 清明
        LocalDate.of(2025, 5, 1), LocalDate.of(2025, 5, 2),   // 五一
        LocalDate.of(2025, 5, 5),   // 五一最后一天（周一休市，旧表遗漏）
        LocalDate.of(2025, 5, 31), LocalDate.of(2025, 6, 1), LocalDate.of(2025, 6, 2),    // 端午
        LocalDate.of(2025, 10, 1), LocalDate.of(2025, 10, 2), LocalDate.of(2025, 10, 3), // 国庆
        LocalDate.of(2025, 10, 4), LocalDate.of(2025, 10, 5), LocalDate.of(2025, 10, 6),
        LocalDate.of(2025, 10, 7), LocalDate.of(2025, 10, 8), // 国庆+中秋连休（旧表遗漏）

        // 2026
        LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2), LocalDate.of(2026, 1, 3),   // 元旦
        LocalDate.of(2026, 2, 16), LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18), // 春节
        LocalDate.of(2026, 2, 19), LocalDate.of(2026, 2, 20), LocalDate.of(2026, 2, 21),
        LocalDate.of(2026, 2, 23),  // 春节连休最后一天（周一，指数 K 线 02-24 复市）
        LocalDate.of(2026, 4, 5), LocalDate.of(2026, 4, 6),     // 清明（4/7 周二开市——旧表误标，已删）
        LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 2), LocalDate.of(2026, 5, 3),     // 五一
        LocalDate.of(2026, 5, 4), LocalDate.of(2026, 5, 5),   // 五一连休（周一/二）
        LocalDate.of(2026, 6, 19), LocalDate.of(2026, 6, 20), LocalDate.of(2026, 6, 21),  // 端午
        LocalDate.of(2026, 9, 25),  // 中秋（八月十五，周五）
        LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 2), LocalDate.of(2026, 10, 3), // 国庆
        LocalDate.of(2026, 10, 4), LocalDate.of(2026, 10, 5), LocalDate.of(2026, 10, 6),
        LocalDate.of(2026, 10, 7), // 国庆连休最后一天（旧表遗漏 → 回测在此日取不到市场快照而中断）

        // 2027
        LocalDate.of(2027, 1, 1), LocalDate.of(2027, 1, 2), LocalDate.of(2027, 1, 3),   // 元旦
        LocalDate.of(2027, 2, 6), LocalDate.of(2027, 2, 7), LocalDate.of(2027, 2, 8),   // 春节
        LocalDate.of(2027, 2, 9), LocalDate.of(2027, 2, 10), LocalDate.of(2027, 2, 11),
        LocalDate.of(2027, 4, 5), LocalDate.of(2027, 4, 6), LocalDate.of(2027, 4, 7),     // 清明
        LocalDate.of(2027, 5, 1), LocalDate.of(2027, 5, 2), LocalDate.of(2027, 5, 3),     // 五一
        LocalDate.of(2027, 6, 9), LocalDate.of(2027, 6, 10), LocalDate.of(2027, 6, 11),   // 端午
        LocalDate.of(2027, 10, 1), LocalDate.of(2027, 10, 2), LocalDate.of(2027, 10, 3), // 国庆
        LocalDate.of(2027, 10, 4), LocalDate.of(2027, 10, 5), LocalDate.of(2027, 10, 6),

        // 2028（端午/中秋经农历天文历法精确换算）
        LocalDate.of(2028, 1, 1), LocalDate.of(2028, 1, 2), LocalDate.of(2028, 1, 3),   // 元旦
        LocalDate.of(2028, 1, 26), LocalDate.of(2028, 1, 27), LocalDate.of(2028, 1, 28), // 春节
        LocalDate.of(2028, 1, 29), LocalDate.of(2028, 1, 30), LocalDate.of(2028, 1, 31),
        LocalDate.of(2028, 4, 4), LocalDate.of(2028, 4, 5), LocalDate.of(2028, 4, 6),     // 清明
        LocalDate.of(2028, 5, 1), LocalDate.of(2028, 5, 2), LocalDate.of(2028, 5, 3),     // 五一
        LocalDate.of(2028, 5, 28),  // 端午（五月初五，农历天文历法精确换算；调休安排以官方公布为准）
        LocalDate.of(2028, 10, 1), LocalDate.of(2028, 10, 2), LocalDate.of(2028, 10, 3), // 国庆（10/3 亦为中秋）
        LocalDate.of(2028, 10, 4), LocalDate.of(2028, 10, 5), LocalDate.of(2028, 10, 6),

        // 2029（端午/中秋经农历天文历法精确换算）
        LocalDate.of(2029, 1, 1), LocalDate.of(2029, 1, 2), LocalDate.of(2029, 1, 3),   // 元旦
        LocalDate.of(2029, 2, 13), LocalDate.of(2029, 2, 14), LocalDate.of(2029, 2, 15), // 春节
        LocalDate.of(2029, 2, 16), LocalDate.of(2029, 2, 17), LocalDate.of(2029, 2, 18),
        LocalDate.of(2029, 4, 4), LocalDate.of(2029, 4, 5), LocalDate.of(2029, 4, 6),     // 清明
        LocalDate.of(2029, 5, 1), LocalDate.of(2029, 5, 2), LocalDate.of(2029, 5, 3),     // 五一
        LocalDate.of(2029, 6, 16),  // 端午（五月初五）
        LocalDate.of(2029, 9, 22),  // 中秋（八月十五）
        LocalDate.of(2029, 10, 1), LocalDate.of(2029, 10, 2), LocalDate.of(2029, 10, 3), // 国庆
        LocalDate.of(2029, 10, 4), LocalDate.of(2029, 10, 5), LocalDate.of(2029, 10, 6)
    );

    /**
     * US major holidays (NYSE) — 规则生成 2024-2030，替代旧表（每年仅 3 个假日，
     * 缺 MLK/感恩节/劳动节等）。NYSE 规则：假日落周六→周五休市、周日→周一休市。
     */
    private static final Set<LocalDate> US_HOLIDAYS = buildUsHolidays(2024, 2030);

    private static Set<LocalDate> buildUsHolidays(int fromYear, int toYear) {
        var set = new java.util.HashSet<LocalDate>();
        for (int y = fromYear; y <= toYear; y++) {
            usAdd(set, LocalDate.of(y, 1, 1));                        // New Year
            usAdd(set, nthWeekday(y, 1, DayOfWeek.MONDAY, 3));        // MLK Day
            usAdd(set, nthWeekday(y, 2, DayOfWeek.MONDAY, 3));        // Presidents Day
            usAdd(set, goodFriday(y));                                // Good Friday
            usAdd(set, LocalDate.of(y, 5, 31)
                .with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))); // Memorial Day
            usAdd(set, LocalDate.of(y, 6, 19));                       // Juneteenth
            usAdd(set, LocalDate.of(y, 7, 4));                        // Independence Day
            usAdd(set, nthWeekday(y, 9, DayOfWeek.MONDAY, 1));        // Labor Day
            usAdd(set, nthWeekday(y, 11, DayOfWeek.THURSDAY, 4));     // Thanksgiving
            usAdd(set, LocalDate.of(y, 12, 25));                      // Christmas
        }
        return Set.copyOf(set);
    }

    /** NYSE 顺延规则：周六 → 周五；周日 → 周一。 */
    private static void usAdd(Set<LocalDate> set, LocalDate h) {
        switch (h.getDayOfWeek()) {
            case SATURDAY -> set.add(h.minusDays(1));
            case SUNDAY -> set.add(h.plusDays(1));
            default -> set.add(h);
        }
    }

    /** 某月第 n 个星期几。 */
    private static LocalDate nthWeekday(int year, int month, DayOfWeek dow, int n) {
        LocalDate first = LocalDate.of(year, month, 1);
        int offset = (dow.getValue() - first.getDayOfWeek().getValue() + 7) % 7;
        return first.plusDays(offset + (n - 1) * 7L);
    }

    /** 复活节（Anonymous Gregorian 算法）前 2 天 = Good Friday。 */
    private static LocalDate goodFriday(int year) {
        int a = year % 19, b = year / 100, c = year % 100;
        int d = b / 4, e = b % 4, f = (b + 8) / 25, g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30, i = c / 4, k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7, m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31, day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day).minusDays(2);
    }

    // HK major holidays (HKEX) — static for common ones
    private static final Set<LocalDate> HK_HOLIDAYS = Set.of(
        // 2024
        LocalDate.of(2024, 1, 1),   // New Year
        LocalDate.of(2024, 2, 10), LocalDate.of(2024, 2, 12), LocalDate.of(2024, 2, 13), // CNY
        LocalDate.of(2024, 7, 1),   // HKSAR Day
        LocalDate.of(2024, 10, 1),  // National Day
        LocalDate.of(2024, 12, 25), LocalDate.of(2024, 12, 26), // Christmas

        // 2025
        LocalDate.of(2025, 1, 1),
        LocalDate.of(2025, 1, 29), LocalDate.of(2025, 1, 30), LocalDate.of(2025, 1, 31),
        LocalDate.of(2025, 7, 1),
        LocalDate.of(2025, 10, 1),
        LocalDate.of(2025, 12, 25), LocalDate.of(2025, 12, 26),

        // 2026
        LocalDate.of(2026, 1, 1),
        LocalDate.of(2026, 2, 17), LocalDate.of(2026, 2, 18), LocalDate.of(2026, 2, 19),
        LocalDate.of(2026, 7, 1),
        LocalDate.of(2026, 10, 1),
        LocalDate.of(2026, 12, 25), LocalDate.of(2026, 12, 26),

        // 2027
        LocalDate.of(2027, 1, 1),
        LocalDate.of(2027, 2, 6), LocalDate.of(2027, 2, 8), LocalDate.of(2027, 2, 9),
        LocalDate.of(2027, 7, 1),
        LocalDate.of(2027, 10, 1),
        LocalDate.of(2027, 12, 25), LocalDate.of(2027, 12, 27)
    );

    private TradingCalendar() {}

    /**
     * 区间内交易日数（**左闭右闭**，按 {@link Market#CN} 日历）。
     *
     * <p>为什么必须有这一个入口：这段"逐日判断是不是交易日再累加"的循环在策略、回测、
     * 预计算里各抄了 8 份。抄错一次（右端开闭、跳过周末的写法）就会让进度条、窗口长度、
     * 采样区间三处口径对不上，而它们都不会报错。
     */
    public static int tradingDaysBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) return 0;
        int n = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (isTradingDay(d, Market.CN)) n++;
        }
        return n;
    }

    /**
     * Check if the given date is a trading day.
     * @return true if the market trades that day; false for weekends and holidays
     */
    public static boolean isTradingDay(LocalDate date, Market market) {
        if (date == null) return false;

        // Weekend check
        DayOfWeek dow = date.getDayOfWeek();
        if (dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY) {
            return false;
        }

        // Holiday check
        return switch (market) {
            case CN -> !CN_HOLIDAYS.contains(date);
            case US -> !US_HOLIDAYS.contains(date);
            case HK -> !HK_HOLIDAYS.contains(date);
        };
    }

    /**
     * 是否命中<b>显式假日表</b>（不含周末判定）。
     *
     * <p>数据质量闸专用：CN 表 2018-2029、US 表 2024-2030 为完整编表区间，
     * 命中即可判定"交易所休市"；区间外日期返回 false（不误杀）。
     * 与 {@link #isTradingDay} 的区别：本方法不把周末算作假日、也不对未编表年份
     * 的未知假日做推断——供"只丢弃确证假日行"的写入门闸使用。
     */
    public static boolean isExplicitHoliday(LocalDate date, Market market) {
        if (date == null) return false;
        return switch (market) {
            case CN -> CN_HOLIDAYS.contains(date);
            case US -> US_HOLIDAYS.contains(date);
            case HK -> HK_HOLIDAYS.contains(date);
        };
    }

    /**
     * Adjust to the last trading day on or before the given date.
     * If the date is a weekend or holiday, walks backward to find
     * the most recent trading day.
     *
     * @param date the target date
     * @param market the market to check holidays for
     * @return the adjusted trading day, or the original date if already valid
     */
    public static LocalDate adjustToLastTradingDay(LocalDate date, Market market) {
        if (date == null) return null;

        LocalDate adjusted = date;
        int daysBack = 0;
        final int MAX_BACKTRACK = 10; // safety limit

        while (!isTradingDay(adjusted, market) && daysBack < MAX_BACKTRACK) {
            adjusted = adjusted.minusDays(1);
            daysBack++;
        }

        if (!isTradingDay(adjusted, market)) {
            LOG.warn("Could not find trading day within {} days before {}, using original date",
                MAX_BACKTRACK, date);
            return date;
        }

        if (daysBack > 0) {
            LOG.debug("Adjusted {} to last trading day: {} ({} days back)",
                date, adjusted, daysBack);
        }

        return adjusted;
    }

    /**
     * Adjust to the next trading day on or after the given date.
     * If the date is a weekend or holiday, walks forward.
     */
    public static LocalDate adjustToNextTradingDay(LocalDate date, Market market) {
        if (date == null) return null;

        LocalDate adjusted = date;
        int daysForward = 0;
        final int MAX_FORWARD = 10;

        while (!isTradingDay(adjusted, market) && daysForward < MAX_FORWARD) {
            adjusted = adjusted.plusDays(1);
            daysForward++;
        }

        if (!isTradingDay(adjusted, market)) {
            LOG.warn("Could not find trading day within {} days after {}, using original date",
                MAX_FORWARD, date);
            return date;
        }

        if (daysForward > 0) {
            LOG.debug("Adjusted {} to next trading day: {} ({} days forward)",
                date, adjusted, daysForward);
        }

        return adjusted;
    }
}
