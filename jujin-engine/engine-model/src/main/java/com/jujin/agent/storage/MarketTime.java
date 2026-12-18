package com.jujin.agent.storage;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 业务时区口径 —— “今天/现在”按哪个时区解释的唯一入口。
 *
 * <p>服务器默认时区（云端 UTC、CI UTC、本机上海）不能作为业务日期基准：
 * 北京时间 00:00–08:00 在 UTC 仍是前一天，A 股交易日、过期日、缓存新鲜度、
 * 定时任务都会整体错一天。A 股/国内数据默认使用 {@link #CN_ZONE}；
 * 跨境标的用 {@link #zone(Market)} 取对应市场时区。
 *
 * <p>这里只负责“墙钟时间 → 业务日期/本地时间”的时区解释，不做时钟注入；
 * 需要可测试/可重放的组件仍应注入 {@code Clock}，生产绑定使用
 * {@link #CN_ZONE}，测试可替换为固定时钟。
 */
public final class MarketTime {

    public static final ZoneId CN_ZONE = ZoneId.of("Asia/Shanghai");
    public static final ZoneId HK_ZONE = ZoneId.of("Asia/Hong_Kong");
    public static final ZoneId US_ZONE = ZoneId.of("America/New_York");

    private MarketTime() {}

    public static ZoneId zone(Market market) {
        return switch (market == null ? Market.CN : market) {
            case CN -> CN_ZONE;
            case HK -> HK_ZONE;
            case US -> US_ZONE;
        };
    }

    /** 默认业务日（A 股时区）。 */
    public static LocalDate today() {
        return LocalDate.now(CN_ZONE);
    }

    /** 按市场时区取当天日期。 */
    public static LocalDate today(Market market) {
        return LocalDate.now(zone(market));
    }

    /** 默认业务当前时间（A 股时区）；用于落库/展示的本地时间戳。 */
    public static LocalDateTime now() {
        return LocalDateTime.now(CN_ZONE);
    }

    /** 某业务日在 A 股时区的起点，用于把 LocalDate 转为跨副本可比较的 Instant。 */
    public static Instant startOfDay(LocalDate date) {
        return date.atStartOfDay(CN_ZONE).toInstant();
    }

    /** 某业务日在指定市场时区的起点。 */
    public static Instant startOfDay(LocalDate date, Market market) {
        return date.atStartOfDay(zone(market)).toInstant();
    }
}
