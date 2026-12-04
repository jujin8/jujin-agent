package com.jujin.agent.quant.backtest;

import com.jujin.agent.storage.Market;

import java.time.LocalDate;
import com.jujin.agent.quant.contract.MarketDataAccess;

/**
 * 成交模型 — 决定以什么价格执行订单。
 *
 * <p>回测与 paper 实盘共用同一 FillModel, 从根上对齐成交逻辑。
 */
@FunctionalInterface
public interface FillModel {

    /**
     * 返回执行价格。
     *
     * @param code      股票代码
     * @param fillDate  执行日
     * @param mkt       市场(CN/US/HK)
     * @param market    市场数据访问(用于获取开盘价/上一日收盘价等)
     * @return 执行价格, &le;0 表示无法成交
     */
    double fillPrice(String code, LocalDate fillDate, Market mkt, MarketDataAccess market);

    /** 次日开盘成交(默认, 消除前视偏差)。无价格返回-1(不可成交)。 */
    static FillModel nextOpen() {
        return (code, date, mkt, m) -> m.openPrice(code, mkt, date).orElse(-1);
    }

    /** 当日收盘成交(有前视偏差, 仅用于改动前后对比)。无价格返回-1(不可成交)。 */
    static FillModel sameDayClose() {
        return (code, date, mkt, m) -> m.closingPrice(code, mkt, date).orElse(-1);
    }

    /**
     * VWAP（成交量加权均价）— 用 OHLC 近似: (开盘+最高+最低+收盘)/4。
     * 消除开盘/收盘单点噪声，比 sameDayClose 更贴近实际成交。
     * 无最高/最低数据时退化到 (开盘+收盘)/2。
     */
    static FillModel vwap() {
        return (code, date, mkt, m) -> {
            var open = m.openPrice(code, mkt, date);
            var close = m.closingPrice(code, mkt, date);
            if (open.isEmpty() && close.isEmpty()) return -1;
            double o = open.orElse(close.getAsDouble());
            double c = close.orElse(open.getAsDouble());
            var high = m.highPrice(code, mkt, date);
            var low = m.lowPrice(code, mkt, date);
            if (high.isPresent() && low.isPresent()) {
                return (o + high.getAsDouble() + low.getAsDouble() + c) / 4.0;
            }
            return (o + c) / 2.0;
        };
    }

    /**
     * TWAP（时间加权均价）— (开盘+收盘)/2。
     * 适用于需要平滑日内价格波动的场景。
     */
    static FillModel twap() {
        return (code, date, mkt, m) -> {
            var open = m.openPrice(code, mkt, date);
            var close = m.closingPrice(code, mkt, date);
            if (open.isEmpty() && close.isEmpty()) return -1;
            double o = open.orElse(close.getAsDouble());
            double c = close.orElse(open.getAsDouble());
            return (o + c) / 2.0;
        };
    }
}
