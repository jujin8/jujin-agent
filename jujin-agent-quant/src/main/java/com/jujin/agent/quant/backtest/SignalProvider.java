package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.Order;

import java.time.LocalDate;
import java.util.List;
import com.jujin.agent.quant.contract.MarketSnapshot;
import com.jujin.agent.quant.contract.Position;

/**
 * 信号源接口 — 回测引擎通过此接口获取每日的交易决策。
 *
 * <h3>实现：</h3>
 * <ul>
 *   <li>{@code ScoringSignalProvider} — 评分驱动（组合回测）</li>
 *   <li>{@code DiagnosisSignalProvider} — LLM 诊断驱动（单股回测，在 analyst 模块）</li>
 * </ul>
 */
public interface SignalProvider {

    /**
     * 返回信号源的策略标识，用于回测结果归因。默认 "unknown"。
     */
    default String strategyId() { return "unknown"; }

    /**
     * 每个交易日调用一次，返回当日操作指令。
     *
     * @param date          当天日期
     * @param snapshot      当天市场全貌（point-in-time）
     * @param holdings      当前持仓（不可变快照）
     * @param availableCash 可用现金
     * @return 当日买卖指令
     */
    List<Order> evaluate(
        LocalDate       date,
        MarketSnapshot  snapshot,
        List<Position>  holdings,
        double          availableCash
    );

    /**
     * **刚刚那次 evaluate 用到的选股分数**：标的代码 → 该策略口径的综合分（0–100）。
     *
     * <p>为什么放在这里而不是塞进 {@link Order}：订单是"要做什么"，分数是"为什么"，
     * 两者生命周期不同（订单隔日成交，分数只对当日选股有意义）。塞进 Order 会让
     * 四个策略的构造点全部改动，而这里加一个默认空实现就够了。
     *
     * <p>默认空实现 —— 不评分的信号源（如 LLM 诊断驱动）本来就没有分数。
     */
    default java.util.Map<String, Double> lastScores() { return java.util.Map.of(); }
}
