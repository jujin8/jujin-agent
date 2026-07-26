package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.Order;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 组合管理器接口 — 持仓状态机。
 *
 * <p>职责：执行订单、扣除费用、T+1 验证、每日估值。
 * 不参与任何交易决策。不依赖交易策略。
 *
 * <p>默认实现 {@link PortfolioManagerImpl} 包含完整的 A 股交易规则。
 */
public interface PortfolioManager {

    /** 退出订单的实际成交信息。 */
    record ExitFill(String code, String name, double shares, double price) {}

    /** 组合状态的不可变快照。 */
    record Snapshot(double cash, double todayFees, List<Position> positions,
                    Map<String, ExitFill> exitFills) {}

    void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config);
    void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config,
               Map<String, Double> fillPrices);
    void revalue(MarketSnapshot snapshot);
    void updateScores(Map<String, Double> scores);
    double nav();
    double availableCash();
    List<Position> positions();
    List<Order> executedToday();
    Map<String, ExitFill> exitFills();
    double todayFees();
    int positionCount();
    Snapshot snapshot();
    void restore(Snapshot snap);
}
