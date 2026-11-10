package com.jujin.agent.quant.backtest;

import java.time.LocalDate;
import com.jujin.agent.quant.contract.Position;

/**
 * 结算模型 — 决定持仓何时可卖、资金何时可用（LEAN ISettlementModel 的 A 股版）。
 *
 * <p>与成交/费用正交：T+1 规则从 PortfolioManager 硬编码中抽出，
 * 便于按市场/证券类型装配不同结算规则（A 股 T+1、可转债 T+0 等）。
 */
@FunctionalInterface
public interface SettlementModel {

    /** 该持仓在 date 是否可卖出。 */
    boolean isSellable(Position pos, LocalDate date);

    /** A 股默认: 当日买入不可卖（T+1）。availableDate = 买入日次日。 */
    static SettlementModel tPlusOne() {
        return (pos, date) -> !date.isBefore(pos.availableDate());
    }

}
