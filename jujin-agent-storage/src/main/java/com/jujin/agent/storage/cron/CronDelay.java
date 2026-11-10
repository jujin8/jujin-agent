package com.jujin.agent.storage.cron;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;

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

    /** 距下一次触发的毫秒数；无法解析返回 -1（调用方应拒绝该表达式）。 */
    public static long msUntilNext(String cron, LocalDateTime now) {
        var parts = cron == null ? new String[0] : cron.trim().split("\\s+");
        if (parts.length != 5) return -1;
        try {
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
                        if (candidate.isAfter(now)) {
                            return Duration.between(now, candidate).toMillis();
                        }
                    }
                }
            }
            return -1;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private static int[] parseField(String s, int min, int max) {
        if ("*".equals(s.trim())) {
            var all = new int[max - min + 1];
            for (int i = 0; i < all.length; i++) all[i] = min + i;
            return all;
        }
        if (s.contains(",")) {
            var parts = s.split(",");
            var out = new int[parts.length];
            for (int i = 0; i < parts.length; i++) out[i] = value(parts[i], min, max);
            return out;
        }
        if (s.contains("-")) {
            var r = s.split("-", 2);
            int from = value(r[0], min, max), to = value(r[1], min, max);
            var out = new int[to - from + 1];
            for (int i = 0; i < out.length; i++) out[i] = from + i;
            return out;
        }
        return new int[]{value(s, min, max)};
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
        for (int d : parseField(s.replace("7", "0"), 0, 6)) {
            bits.set(d == 0 ? 7 : d);        // 0 → 周日(7)
        }
        return bits;
    }
}
