package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.Order;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 回测事件出口 — 引擎在关键节点回调，默认全 no-op。
 *
 * <p><strong>为什么不用 EventBus 直连引擎</strong>：EventBus 构造需要 IoC Container，
 * 引擎核心保持容器无关（115 个无容器单测不受影响）。app 模块提供
 * EventBus 实现（{@code BacktestEventBridge}），发布 {@link BacktestEvents} 记录。
 *
 * <p>进度（每日回调）不在此接口 — 沿用 {@code run(...)} 的 {@code onDay} Consumer，
 * 由调用方决定推送粒度。
 */
public interface BacktestEventSink {

    /** 回测开始（strategyId + 日历日区间长度 + 时空边界）。 */
    default void onStarted(String strategyId, int totalDays, LocalDate start, LocalDate end) {}

    /** 当日有订单成交（执行完成后，含当日持仓净值）。 */
    default void onOrderExecuted(LocalDate date, List<Order> executed,
                                 Map<String, PortfolioManager.ExitFill> exitFills, double nav) {}

    /**
     * 回测计算完成（引擎 run() 返回前回调）。
     * <p>注意：回调时结果尚未持久化（handler 在 run() 返回后 persist）。
     * 需要"完成事件"语义的消费者应由调用方在 persist 完成后显式发布终态事件。
     */
    default void onCompleted(BacktestResult result) {}

    /** 回测失败（引擎内异常向上抛前调用，随后异常继续上抛由调用方处理）。 */
    default void onFailed(String error) {}

    /** 空实现 — 引擎默认值。 */
    static BacktestEventSink noop() {
        return new BacktestEventSink() {};
    }
}
