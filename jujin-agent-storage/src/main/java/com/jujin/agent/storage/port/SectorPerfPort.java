package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 全市场区间表现的读取端口 —— 板块强度/时间序列的原料。
 *
 * <p>只回答"截至某日，每只股票每天涨了多少"：
 * <ul>
 *   <li>{@link Perf#latestChange()}：最后交易日相对前一交易日的涨跌幅；</li>
 *   <li>{@link Perf#windowReturn()}：窗口首日收盘 → 最后交易日收盘的区间收益；</li>
 *   <li>{@link History}：逐日收益矩阵，供多窗口累计与时间序列复用一次加载。</li>
 * </ul>
 * 数据来自每日全市场快照（{@code daily_universe}），一次区间预加载，
 * 不逐股查 K 线；板块归属由上层用分类索引拼接。
 */
public interface SectorPerfPort {

    /** 单只股票在窗口内的表现；数据不足的字段为 null。 */
    record Perf(Double latestChange, Double windowReturn) {}

    /** 实际使用的窗口（首尾交易日）。 */
    record Window(LocalDate start, LocalDate end) {}

    /** 一次计算结果；days 是实际可用的收益区间数（≤ 请求值）。 */
    record Result(Window window, Map<String, Perf> perf, int days) {}

    /**
     * 逐日收益矩阵。
     *
     * <p>{@code dates} 是"收益日"（每个元素相对前一交易日）；{@code baseDate} 是
     * 第一个收益日的前一交易日。{@code returns[day][column]} 为 NaN 表示该股当天
     * 缺价格/停牌。列按 {@code index}（code → 列号）对齐。
     */
    record History(LocalDate baseDate, List<LocalDate> dates,
                   Map<String, Integer> index, double[][] returns) {

        public int days() { return dates.size(); }

        public int size() { return index.size(); }

        public Double returnAt(int day, String code) {
            Integer col = index.get(code);
            if (col == null || day < 0 || day >= dates.size()) return null;
            double v = returns[day][col];
            return Double.isFinite(v) ? v : null;
        }

        /** 某列最近 {@code dayCount} 个收益日的累计收益；任一天缺数据返回 null。 */
        public Double windowReturn(int column, int dayCount) {
            int n = Math.min(Math.max(dayCount, 1), dates.size());
            if (column < 0 || column >= size()) return null;
            double cum = 1;
            for (int d = dates.size() - n; d < dates.size(); d++) {
                double r = returns[d][column];
                if (!Double.isFinite(r)) return null;
                cum *= 1 + r;
            }
            return cum - 1;
        }

        public Double windowReturn(int dayCount, String code) {
            Integer col = index.get(code);
            return col == null ? null : windowReturn(col, dayCount);
        }

        /** 回看 {@code dayCount} 个收益日时，窗口首日的**价格日**（用于展示区间）。 */
        public LocalDate startFor(int dayCount) {
            int n = Math.min(Math.max(dayCount, 1), dates.size());
            return n >= dates.size() ? baseDate : dates.get(dates.size() - n - 1);
        }
    }

    /**
     * 回看 {@code maxDays} 个收益日的逐日收益。没有可用快照（或不足两个交易日）
     * 返回 empty。{@code endOrNull=null} 表示数据里最近的一天。
     */
    Optional<History> history(LocalDate endOrNull, int maxDays);

    /**
     * 计算截至 {@code endOrNull}（null = 数据里最近的一天）回看 {@code windowDays}
     * 个交易日的全市场表现。没有可用快照（或不足两个交易日）返回 empty。
     */
    Optional<Result> compute(LocalDate endOrNull, int windowDays);
}
