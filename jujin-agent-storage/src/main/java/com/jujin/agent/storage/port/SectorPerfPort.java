package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;

/**
 * 全市场区间表现的读取端口 —— 板块强度/涨跌分布的原料。
 *
 * <p>只回答"截至某日、回看 N 个交易日，每只股票涨了多少"：
 * <ul>
 *   <li>{@link Perf#latestChange()}：最后交易日相对前一交易日的涨跌幅；</li>
 *   <li>{@link Perf#windowReturn()}：窗口首日收盘 → 最后交易日收盘的区间收益。</li>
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
     * 计算截至 {@code endOrNull}（null = 数据里最近的一天）回看 {@code windowDays}
     * 个交易日的全市场表现。没有可用快照（或不足两个交易日）返回 empty。
     */
    Optional<Result> compute(LocalDate endOrNull, int windowDays);
}
