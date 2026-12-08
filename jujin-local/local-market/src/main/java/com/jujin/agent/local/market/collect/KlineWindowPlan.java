package com.jujin.agent.local.market.collect;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * K 线回填窗口规划 —— **近→远、不重叠、覆盖到地板日期**。
 *
 * <p>先保证全市场都有最近约两年的数据，再逐窗口向历史推进；任何窗口中断，
 * 近端数据仍然可用。
 */
public final class KlineWindowPlan {

    /** 半开？不，闭区间 [start, end]。 */
    public record Window(LocalDate start, LocalDate end) {
        public Window {
            if (start == null || end == null || start.isAfter(end)) {
                throw new IllegalArgumentException("窗口起止非法: " + start + " → " + end);
            }
        }
    }

    private KlineWindowPlan() {}

    /**
     * @param floor      地板日期（最早回填到这一天）
     * @param today      今天（最新窗口的结束日）
     * @param windowDays 每个窗口的日历天数（≈2 年 = 730）
     * @return 近→远的窗口列表；floor > today 时为空
     */
    public static List<Window> plan(LocalDate floor, LocalDate today, int windowDays) {
        if (floor == null || today == null) return List.of();
        if (windowDays < 1) throw new IllegalArgumentException("windowDays 必须 ≥ 1");
        var out = new ArrayList<Window>();
        LocalDate end = today;
        while (!end.isBefore(floor)) {
            LocalDate start = end.minusDays(windowDays - 1L);
            if (start.isBefore(floor)) start = floor;
            out.add(new Window(start, end));
            end = start.minusDays(1);
        }
        return List.copyOf(out);
    }
}
