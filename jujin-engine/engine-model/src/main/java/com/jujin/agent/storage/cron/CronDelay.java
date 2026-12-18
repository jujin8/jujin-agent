package com.jujin.agent.storage.cron;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * 极简 cron：**{@code MM HH * * DOW}**（分 时 * * 周几）。
 *
 * <h2>为什么从 {@code ScheduleManager} 里抽出来</h2>
 * 用户定时任务（schedule）与基础设施调度（collect/batch）需要**同一套 cron 语义**，
 * 否则会出现"同一个表达式在两边下次触发时间不同"这种最难查的 bug。
 * 抽成一份，两边都调它。
 *
 * <p>支持：星号、`MM`、`MM-MM`（分/时）、`1-5`、`1,3,5`、`0` 或 `7` = 周日。
 * **不支持步长**（形如 星斜杠 5）—— 用不到就先不做，**解析不了就返回 -1**，
 * 让调用方响亮拒绝，而不是静默错配时间。
 *
 * <p>（注：本注释里故意不写那两个字符，否则会提前闭合块注释 —— 踩过一次。）
 */
public final class CronDelay {

    private CronDelay() {}

    /** 距下一次触发的毫秒数；{@code now} 必须已按目标业务时区本地化。 */
    public static long msUntilNext(String cron, LocalDateTime now) {
        LocalDateTime next = nextAfter(cron, now);
        return next == null ? -1 : Duration.between(now, next).toMillis();
    }

    /**
     * 按显式业务时区计算距下一次触发的毫秒数；cron 的“时/分/周几”按 {@code zone}
     * 的墙上时间解释，不受服务器默认时区影响。无法解析返回 -1。
     */
    public static long msUntilNext(String cron, Instant now, ZoneId zone) {
        if (now == null || zone == null) return -1;
        LocalDateTime next = nextAfter(cron, now.atZone(zone).toLocalDateTime());
        if (next == null) return -1;
        return Duration.between(now, next.atZone(zone).toInstant()).toMillis();
    }

    private static LocalDateTime nextAfter(String cron, LocalDateTime now) {
        if (now == null) return null;
        var parts = cron == null ? new String[0] : cron.trim().split("\\s+");
        if (parts.length != 5) return null;
        try {
            // 当前语法只支持「分 时 * * 周几」；日/月字段写了别的值不能静默当成 "*" 执行。
            if (!"*".equals(parts[2].trim()) || !"*".equals(parts[3].trim())) return null;
            var minutes = parseField(parts[0], 0, 59);
            var hours = parseField(parts[1], 0, 23);
            var dows = parseDow(parts[4]);
            // 最远看 8 天（覆盖一周 + 当天已过）
            for (int dayOffset = 0; dayOffset <= 8; dayOffset++) {
                var date = now.toLocalDate().plusDays(dayOffset);
                if (!dows.get(date.getDayOfWeek().getValue())) continue;
                for (int h : hours) {
                    for (int mi : minutes) {
                        var candidate = LocalDateTime.of(date, LocalTime.of(h, mi));
                        if (candidate.isAfter(now)) return candidate;
                    }
                }
            }
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static int[] parseField(String s, int min, int max) {
        String trimmed = s == null ? "" : s.trim();
        if ("*".equals(trimmed)) {
            var all = new int[max - min + 1];
            for (int i = 0; i < all.length; i++) all[i] = min + i;
            return all;
        }
        var values = new java.util.TreeSet<Integer>();
        for (String rawPart : trimmed.split(",")) {
            String part = rawPart.trim();
            if (part.isEmpty()) throw new IllegalArgumentException("cron 字段含空片段");
            int dash = part.indexOf('-');
            if (dash > 0) {
                if (part.indexOf('-', dash + 1) >= 0) {
                    throw new IllegalArgumentException("cron 字段范围非法: " + part);
                }
                int from = value(part.substring(0, dash), min, max);
                int to = value(part.substring(dash + 1), min, max);
                if (from > to) throw new IllegalArgumentException("cron 范围倒置: " + part);
                for (int v = from; v <= to; v++) values.add(v);
            } else {
                values.add(value(part, min, max));
            }
        }
        return values.stream().mapToInt(Integer::intValue).toArray();
    }

    private static int value(String s, int min, int max) {
        int v = Integer.parseInt(s.trim());
        if (v < min || v > max) {
            throw new IllegalArgumentException("cron 字段越界 " + min + "-" + max + ": " + s);
        }
        return v;
    }

    /** 星期（1=周一 … 7=周日；0 视为周日）。 */
    private static java.util.BitSet parseDow(String s) {
        var bits = new java.util.BitSet(8);
        // 不能先把 "7" 全局替换成 "0"：那会把 "1-7" 变成 "1-0"、把 "6-7" 变成 "6-0"，
        // 合法范围直接解析失败。逐个值解析后把 0/7 都映射到周日槽位 7。
        for (int d : parseField(s, 0, 7)) {
            bits.set(d == 0 || d == 7 ? 7 : d);
        }
        return bits;
    }
}
