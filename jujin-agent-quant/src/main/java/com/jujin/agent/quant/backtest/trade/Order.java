package com.jujin.agent.quant.backtest.trade;

import com.jujin.agent.quant.contract.EntryMode;
import com.jujin.agent.quant.contract.ExitReason;

/**
 * 交易订单 — 信号层发给组合管理层的操作指令。
 * <p>不可变，创建后即确定全部参数。
 */
public sealed interface Order {

    /** 入场订单（shares 由组合层按资金与整手计算，策略侧传 0）。 */
    record Enter(String code, String name, EntryMode mode, double shares,
                 double price, String reason) implements Order {}

    /** 出场订单。 */
    record Exit(String code, ExitReason reason, String detail) implements Order {}

    /** 加减仓订单。 */
    record Adjust(String code, AdjustType type, double deltaRatio, String reason) implements Order {}
}
