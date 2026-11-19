package com.jujin.agent.indicators;

import java.math.BigDecimal;
import java.util.List;

/**
 * 指标端点的**响应 DTO** —— 唯一构造点在这里，handler 不再拼 Map。
 *
 * <h2>为什么每类指标一个 Row</h2>
 * 指标的列是**随指标不同**的（MACD 有 dif/dea/macdHist，RSI 只有 rsi…）。若用"全字段并集"
 * 的一行，序列化出来的每一行都会带上十几个 null —— 前端按 {@code Object.keys(row)} 生成表格列，
 * 会立刻多出十几列空值。所以按指标分开定义，JSON 里只有该指标真实的列。
 *
 * <p>契约（{@code docs/openapi.json}）里对应一个开放的 {@code IndicatorRow}：`date` 必有、
 * 其余数值可选。契约是超集，真实载荷是各自的精确形状 —— 这与本项目"契约防删字段/改类型，
 * 不禁止多字段"的口径一致。
 */
public final class IndicatorViews {

    private IndicatorViews() {}

    /** 一行指标：`date` 恒有，其余按指标而定。 */
    public sealed interface Row permits MacdRow, RsiRow, KdjRow, BollRow, MaRow {
        String date();
    }

    public record MacdRow(String date, BigDecimal dif, BigDecimal dea, BigDecimal macdHist)
        implements Row {}

    public record RsiRow(String date, BigDecimal rsi) implements Row {}

    public record KdjRow(String date, BigDecimal k, BigDecimal d, BigDecimal j) implements Row {}

    public record BollRow(String date, BigDecimal upper, BigDecimal middle, BigDecimal lower,
                          BigDecimal bandwidth) implements Row {}

    public record MaRow(String date, BigDecimal ma5, BigDecimal ma10, BigDecimal ma20,
                        BigDecimal ma60) implements Row {}

    /**
     * 成功响应。
     *
     * @param indicator 指标口径，如 {@code MACD(12,26,9)}（前端直接展示）
     * @param data      按时间升序的行
     * @param error     成功时恒为 null；保留字段是为了让"未知指标"仍是 200 + 说明
     *                  （旧行为就是 200，改成 400 会让前端把上一条指标数据留在页面上）
     */
    public record Response(String indicator, List<Row> data, String error) {

        public static Response ok(String indicator, List<Row> data) {
            return new Response(indicator, data == null ? List.of() : List.copyOf(data), null);
        }

        public static Response error(String message) {
            return new Response(null, List.of(), message);
        }
    }
}
