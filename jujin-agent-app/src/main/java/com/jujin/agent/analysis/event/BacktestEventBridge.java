package com.jujin.agent.analysis.event;

import com.jujin.agent.quant.backtest.BacktestEventSink;
import com.jujin.agent.quant.backtest.BacktestEvents;
import com.jujin.agent.quant.backtest.BacktestResult;
import com.jujin.agent.quant.backtest.PortfolioManager;
import com.jujin.agent.quant.backtest.trade.Order;
import com.jujin.freeway.ioc.event.EventBus;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 回测事件桥 — 把引擎的 {@link BacktestEventSink} 回调翻译为 {@link BacktestEvents}
 * 记录发布到 Freeway EventBus（SSE / WebHook / 前端消费）。
 *
 * <p>每次回测一个实例（持有 runId），由 {@code BacktestRun} handler 创建。
 */
public final class BacktestEventBridge implements BacktestEventSink {

    private final String runId;
    private final EventBus bus;
    private volatile String strategyId = "";
    private volatile int totalDays = 0;
    private volatile BacktestResult lastResult;  // 引擎 onCompleted 缓存，persist 后由 handler 发布

    /** 进度节流: 每个 runId 最多 1 次/秒 — 250 交易日的事件量降为 ~秒级; 终态不受节流。 */
    private static final long PROGRESS_MIN_INTERVAL_NANOS = 1_000_000_000L;
    private volatile long lastProgressNanos = 0;

    public BacktestEventBridge(String runId, EventBus bus) {
        this.runId = runId;
        this.bus = bus;
    }

    /** 每日进度（由 handler 的 onDay 回调调用 — 引擎不感知 runId/推送粒度）。 */
    public void progress(LocalDate date, int currentDay) {
        long now = System.nanoTime();
        if (now - lastProgressNanos < PROGRESS_MIN_INTERVAL_NANOS) return;
        lastProgressNanos = now;
        bus.publishEvent(new BacktestEvents.Progress(runId, strategyId, currentDay, totalDays, date));
    }

    /** 失败事件（由 handler 的 catch 调用，引擎异常保持上抛语义）。 */
    public void failed(String error) {
        bus.publishEvent(new BacktestEvents.Failed(runId, strategyId, error));
    }

    /**
     * 完成事件 — 由 handler 在 {@code serializer.persist} 之后调用。
     * <p>引擎的 {@code onCompleted} 只缓存结果，不发布：persist 完成前发布会让
     * 事件消费者（CLI 收到 completed 立即取结果）落在文件写入窗口内 → 404。
     */
    public void publishCompleted() {
        var r = lastResult;
        if (r != null) {
            bus.publishEvent(new BacktestEvents.Completed(runId, r.strategyId(), r.metrics()));
        }
    }

    // ── BacktestEventSink（引擎回调） ──

    @Override
    public void onStarted(String strategyId, int totalDays, LocalDate start, LocalDate end) {
        this.strategyId = strategyId;
        this.totalDays = totalDays;
        bus.publishEvent(new BacktestEvents.Started(runId, strategyId, totalDays, start, end));
    }

    @Override
    public void onOrderExecuted(LocalDate date, List<Order> executed,
                                Map<String, PortfolioManager.ExitFill> exitFills, double nav) {
        onOrderExecuted(date, executed, exitFills, nav, Map.of());
    }

    @Override
    public void onOrderExecuted(LocalDate date, List<Order> executed,
                                Map<String, PortfolioManager.ExitFill> exitFills, double nav,
                                Map<String, Double> scores) {
        bus.publishEvent(new BacktestEvents.OrderExecuted(runId, date, executed, exitFills, nav, scores));
    }

    @Override
    public void onCompleted(BacktestResult result) {
        this.lastResult = result;  // 不立即发布 — 见 publishCompleted()
    }
}
