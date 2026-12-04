package com.jujin.agent.quant.contract;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;
import java.util.List;
import java.util.OptionalDouble;
import com.jujin.agent.storage.port.KlineReadPort;

/**
 * 市场数据获取接口 — 回测引擎通过此接口获取任意历史日期的数据。
 * <p>默认实现 KlineMarketDataAccess 基于 KlineReadPort + SectorHeatService。
 * 测试时可注入内存实现。
 */
public interface MarketDataAccess {

    /** 获取指定日期的完整市场快照 */
    MarketSnapshot snapshot(LocalDate date, Market market);

    /** 获取单只股票在指定日期的收盘价 */
    OptionalDouble closingPrice(String code, Market market, LocalDate date);

    /** 获取单只股票在指定日期的开盘价（用于 NextOpenFill）。 */
    OptionalDouble openPrice(String code, Market market, LocalDate date);

    /** 获取单只股票在指定日期的最高价（用于 VWAP）。默认退化到 max(open, close)。 */
    default OptionalDouble highPrice(String code, Market market, LocalDate date) {
        var o = openPrice(code, market, date);
        var c = closingPrice(code, market, date);
        if (o.isEmpty() && c.isEmpty()) return OptionalDouble.empty();
        return OptionalDouble.of(Math.max(o.orElse(0), c.orElse(0)));
    }

    /** 获取单只股票在指定日期的最低价（用于 VWAP）。默认退化到 min(open, close)。 */
    default OptionalDouble lowPrice(String code, Market market, LocalDate date) {
        var o = openPrice(code, market, date);
        var c = closingPrice(code, market, date);
        if (o.isEmpty() && c.isEmpty()) return OptionalDouble.empty();
        return OptionalDouble.of(Math.min(o.orElse(0), c.orElse(0)));
    }

    /** 向前回溯最近的有效价格（停牌时用） */
    OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback);

    /**
     * 指定日期的成交量（股）。无数据返回 empty（不设闸门）；
     * 有数据且为 0 → 视为无成交（停牌/一字板），订单无法成交。
     */
    default OptionalDouble volume(String code, Market market, LocalDate date) {
        return OptionalDouble.empty();
    }

    /**
     * 历史 K 线窗口（策略自算指标用）。默认空 — 实现方按需提供。
     * 语义: [from, to] 闭区间，仅含该股票实际交易日。
     */
    default List<com.jujin.agent.storage.KLineBar> historyBars(String code, Market market,
                                                            LocalDate from, LocalDate to) {
        return List.of();
    }

    /**
     * 基准指数截至指定日期的近 20 个交易日涨跌幅（过热闸门用）。
     * 默认基于 {@link #historyBars}；基准指数走独立子目录的实现应覆写。
     * 数据不足 20 日返回 0。
     */
    default double benchmarkChange20d(String benchmarkCode, LocalDate date) {
        var bars = historyBars(benchmarkCode, Market.CN, date.minusDays(40), date);
        if (bars.size() < 20) return 0;
        double p0 = bars.get(bars.size() - 20).close().doubleValue();
        double p1 = bars.get(bars.size() - 1).close().doubleValue();
        return p0 > 0 ? p1 / p0 - 1 : 0;
    }

    /**
     * 基准指数截至指定日期的单日涨跌幅（清仓冷却的暴涨解除用）。
     * 默认基于 {@link #historyBars}；基准指数走独立子目录的实现应覆写。
     * 数据不足 2 日返回 0。
     */
    default double benchmarkChange1d(String benchmarkCode, LocalDate date) {
        var bars = historyBars(benchmarkCode, Market.CN, date.minusDays(10), date);
        if (bars.size() < 2) return 0;
        double p0 = bars.get(bars.size() - 2).close().doubleValue();
        double p1 = bars.get(bars.size() - 1).close().doubleValue();
        return p0 > 0 ? p1 / p0 - 1 : 0;
    }

    /**
     * 基准指数均线空头排列判定（结构性熊市识别）: MA20 < MA60 < MA200。
     * 诊断实证: 399006 在 2023-05 起空头排列持续到 2024-09(比 regime 提前3月),
     * momentum 2023 大亏月(5/7/9/11月)全部落在空头期; 但空头期包含
     * 2024-02/09 政策底反弹, 需配合单日暴涨解除使用。
     * 默认基于 {@link #historyBars}；基准指数走独立子目录的实现应覆写。
     * 数据不足 200 日返回 false。
     */
    default boolean benchmarkBearishMA(String benchmarkCode, LocalDate date) {
        var bars = historyBars(benchmarkCode, Market.CN, date.minusDays(400), date);
        if (bars.size() < 200) return false;
        double ma20 = 0, ma60 = 0, ma200 = 0;
        int n = bars.size();
        for (int i = n - 20; i < n; i++) ma20 += bars.get(i).close().doubleValue();
        for (int i = n - 60; i < n; i++) ma60 += bars.get(i).close().doubleValue();
        for (int i = n - 200; i < n; i++) ma200 += bars.get(i).close().doubleValue();
        ma20 /= 20; ma60 /= 60; ma200 /= 200;
        return ma20 < ma60 && ma60 < ma200;
    }

    /**
     * 基准指数 MA20 < MA60（短期弱势判定, 均线否决用）。
     * 比空头排列(MA20<MA60<MA200)更敏感: 2023-04/07 弱震荡与 2026-06/07
     * 高位崩盘均发生在 MA20<MA60 但 MA20 未跌破 MA200 的阶段。
     */
    default boolean benchmarkMa20BelowMa60(String benchmarkCode, LocalDate date) {
        var bars = historyBars(benchmarkCode, Market.CN, date.minusDays(400), date);
        if (bars.size() < 60) return false;
        double ma20 = 0, ma60 = 0;
        int n = bars.size();
        for (int i = n - 20; i < n; i++) ma20 += bars.get(i).close().doubleValue();
        for (int i = n - 60; i < n; i++) ma60 += bars.get(i).close().doubleValue();
        return ma20 / 20 < ma60 / 60;
    }

    /**
     * 基准指数 MA20 是否在 MA200 下方（长期弱势判定）。
     * 宽度清仓的均线条件: 宽度弱(中位个股<-1.5%)且长期弱势才清仓 —
     * 牛市回调(2025-01 MA20>MA200)宽度弱但不应清仓(回调是启动机会);
     * 真熊市(2023-05起/2024-01/04 MA20<MA200)清仓规避。
     */
    default boolean benchmarkMa20BelowMa200(String benchmarkCode, LocalDate date) {
        var bars = historyBars(benchmarkCode, Market.CN, date.minusDays(400), date);
        if (bars.size() < 200) return false;
        double ma20 = 0, ma200 = 0;
        int n = bars.size();
        for (int i = n - 20; i < n; i++) ma20 += bars.get(i).close().doubleValue();
        for (int i = n - 200; i < n; i++) ma200 += bars.get(i).close().doubleValue();
        return ma20 / 20 < ma200 / 200;
    }
}
