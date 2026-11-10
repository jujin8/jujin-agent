package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.Order;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 回测生命周期事件 — 由 app 层桥接发布到 Freeway {@code EventBus}，
 * 供 SSE 实时推送 / WebHook 通知 / 前端可视化消费。
 *
 * <p>纯数据 record，不依赖框架；引擎核心通过 {@link BacktestEventSink} 无感发出，
 * 事件 → EventBus 的翻译在 app 模块完成（保持引擎容器无关、单测友好）。
 */
public sealed interface BacktestEvents {

    /** 回测开始。 */
    record Started(String runId, String strategyId, int totalDays,
                   LocalDate start, LocalDate end) implements BacktestEvents {}

    /** 每日进度。 */
    record Progress(String runId, String strategyId, int currentDay, int totalDays,
                    LocalDate date) implements BacktestEvents {}

    /** 回测完成（含汇总指标）。 */
    record Completed(String runId, String strategyId, BacktestMetrics metrics) implements BacktestEvents {}

    /** 回测失败。 */
    record Failed(String runId, String strategyId, String error) implements BacktestEvents {}

    /** 当日有订单成交（交易台账/成交流）。 */
    /**
     * 当日有成交。
     *
     * @param scores 这批决策的选股分数（标的 → 策略口径综合分 0–100）。
     *               **只含本次成交的标的**，不是全市场 —— 几千只的映射塞进事件没有意义，
     *               而且会顺着 SSE 推给浏览器。
     */
    record OrderExecuted(String runId, LocalDate date, List<Order> orders,
                         Map<String, PortfolioManager.ExitFill> exitFills, double nav,
                         Map<String, Double> scores) implements BacktestEvents {
        /** 兼容旧调用（无分数）。 */
        public OrderExecuted(String runId, LocalDate date, List<Order> orders,
                             Map<String, PortfolioManager.ExitFill> exitFills, double nav) {
            this(runId, date, orders, exitFills, nav, Map.of());
        }
    }
}
