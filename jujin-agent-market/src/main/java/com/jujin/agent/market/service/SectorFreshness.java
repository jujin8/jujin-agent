package com.jujin.agent.market.service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;

/**
 * 板块快照的新鲜度判定。
 *
 * <p>板块数据是日频且周末没有新快照：最新日期在“昨天”仍算可用，
 * 早于昨天才标记 stale。调用方同时拿到 asOf/staleDays，不能把旧快照
 * 当成今天的数据，也不能在周六把周五快照误报为过期。
 */
public final class SectorFreshness {

    /** 允许落后 1 个自然日（覆盖周末/盘前）；更久则标记 stale。 */
    public static final int STALE_AFTER_DAYS = 1;

    private SectorFreshness() {}

    public record Status(LocalDate asOf, boolean stale, Long staleDays) {}

    public static Status of(LocalDate latest, LocalDate today) {
        if (latest == null) return new Status(null, true, null);
        long days = Math.max(0, ChronoUnit.DAYS.between(latest, today));
        return new Status(latest, latest.isBefore(today.minusDays(STALE_AFTER_DAYS)), days);
    }
}
