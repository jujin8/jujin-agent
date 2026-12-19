package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.contract.StrategyPlugin;
import com.jujin.agent.quant.strategy.MomentumPlugin;
import com.jujin.freeway.commons.scoped.Defer;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回测**成功收尾**的提交语义：通知失败不得翻状态。
 *
 * <p>修复前的缺陷（实测可复现的代码路径）：{@code listener.done} 写在 try 里，
 * 它一抛异常就落进 catch，把刚刚写好的 DONE 覆盖成 FAILED ——
 * 于是结果文件在、报告说成功，而状态接口说失败。用户看到的是"跑完了但显示失败"。
 *
 * <p>现在把通知登记成作用域内的延迟动作：
 * <ul>
 *   <li>成功路径：作用域关闭时执行，异常只记日志</li>
 *   <li>失败路径：整个托盘丢弃，不会误发"完成"通知</li>
 * </ul>
 *
 * <p>这里不跑引擎（{@code BacktestEngine} 是 final，起跑要 16G 因子库），
 * 直接驱动 {@code finishRun} —— 它正是 worker 成功路径调用的那一个方法。
 */
class BacktestJobCompletionTest {

    private static final List<StrategyPlugin> PLUGINS = List.of(new MomentumPlugin());
    private static final LocalDate FROM = LocalDate.of(2024, 1, 2);
    private static final LocalDate TO = LocalDate.of(2024, 3, 29);

    private static BacktestJobService service() {
        return new BacktestJobService(PLUGINS, null, null, null, null);
    }

    private static BacktestResult result() {
        var cfg = new BacktestConfig(FROM, TO, 100_000, 0.001, 0.0003, 0.002,
            "000300", 5.0, 0.00001, Map.of());
        var metrics = new BacktestMetrics(0.1, 0.2, 0.05, 0.05, 1.1, 1.0, -0.08,
            2.5, 0.5, 1.4, 12, 0.6, 0.1, 60, 8);
        return new BacktestResult(cfg, "momentum", List.of(), metrics);
    }

    private static BacktestJobService.Run running(String runId) {
        return new BacktestJobService.Run(runId, BacktestJobService.State.RUNNING,
            "momentum", FROM, TO, 0, null, 0, 0, 59, "");
    }

    /** 通知抛异常：不得冒泡，且状态必须仍是 DONE。 */
    @Test
    void notifyFailureDoesNotFlipCompletedRunToFailed() {
        var svc = service();
        svc.track(running("bt1"));
        var notified = new AtomicBoolean();

        var throwingListener = new BacktestJobService.Listener() {
            @Override public void done(String runId, BacktestResult r, long ms, int days) {
                notified.set(true);
                throw new IllegalStateException("SSE 客户端已断开");
            }
        };

        // 模拟 worker：作用域内收尾
        assertDoesNotThrow(() -> Defer.within(
            () -> svc.finishRun("bt1", result(), 1234L, 59, throwingListener)),
            "通知失败不该从作用域里抛出来");

        assertTrue(notified.get(), "通知本身必须真的被执行过");
        assertEquals(BacktestJobService.State.DONE, svc.status("bt1").state(),
            "回测已经跑完并落盘，通知失败不能把状态翻成 FAILED");
    }

    /** 正常路径：状态 DONE，通知执行一次。 */
    @Test
    void completedRunReportsDoneAndNotifiesOnce() {
        var svc = service();
        svc.track(running("bt2"));
        var calls = new java.util.concurrent.atomic.AtomicInteger();

        Defer.within(() -> svc.finishRun("bt2", result(), 10L, 59,
            new BacktestJobService.Listener() {
                @Override public void done(String runId, BacktestResult r, long ms, int days) {
                    calls.incrementAndGet();
                }
            }));

        var run = svc.status("bt2");
        assertEquals(BacktestJobService.State.DONE, run.state());
        assertEquals(100, run.percent());
        assertTrue(run.summary().contains("10.00%"), run.summary());
        assertEquals(1, calls.get(), "通知只该发一次");
    }

    /** 失败路径：作用域抛出 → 延迟动作整个丢弃，不会误发"完成"。 */
    @Test
    void failedRunDoesNotSendCompletionNotification() {
        var svc = service();
        svc.track(running("bt3"));
        var notified = new AtomicBoolean();

        assertThrows(IllegalStateException.class, () -> Defer.within(() -> {
            svc.finishRun("bt3", result(), 10L, 59, new BacktestJobService.Listener() {
                @Override public void done(String runId, BacktestResult r, long ms, int days) {
                    notified.set(true);
                }
            });
            throw new IllegalStateException("收尾中途炸了");
        }));

        assertFalse(notified.get(), "作用域失败时延迟通知必须被丢弃");
    }

    /** 组装/工厂阶段的失败也必须落 FAILED，不能把 run 永远留在 RUNNING。 */
    @Test
    void setupFailureMarksRunFailedAndReleasesSlot() throws Exception {
        StrategyPlugin base = new MomentumPlugin();
        var failing = new StrategyPlugin() {
            @Override public String id() { return base.id(); }
            @Override public String label() { return base.label(); }
            @Override public String description() { return base.description(); }
            @Override public int suggestedDays() { return base.suggestedDays(); }
            @Override public String benchmarkCode() { return base.benchmarkCode(); }
            @Override public java.util.Map<com.jujin.agent.quant.factor.Factor, Double> factorWeights() {
                return base.factorWeights();
            }
            @Override public com.jujin.agent.quant.contract.ScoreSlot slot() { return base.slot(); }
            @Override public com.jujin.agent.quant.contract.TradingStrategy createStrategy() {
                return base.createStrategy();
            }
            @Override public int scoreRefreshInterval() {
                throw new IllegalStateException("factory boom");
            }
        };
        var signals = new ScoringSignalProviderFactory(null, null, null, null, null, null, null, 7);
        var svc = new BacktestJobService(List.of(failing), new BacktestEngine(), signals,
            new KlineMarketDataAccessFactory(null, null), null, 1);
        var failedNotified = new AtomicBoolean();
        var submitted = svc.submit(BacktestJobService.Request.basic("momentum", FROM, TO, 100_000),
            new BacktestJobService.Listener() {
                @Override public void failed(String runId, String error) { failedNotified.set(true); }
            });
        var accepted = assertInstanceOf(BacktestJobService.Accepted.class, submitted);

        // 状态在 listener.failed 之前写入；两者都到达终态后再断言，避免竞态。
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline
                && (svc.status(accepted.runId()).state() == BacktestJobService.State.RUNNING
                    || !failedNotified.get())) {
            Thread.sleep(20);
        }
        var finished = svc.status(accepted.runId());
        assertEquals(BacktestJobService.State.FAILED, finished.state(),
            "工厂阶段抛异常不能把 run 留在 RUNNING");
        assertTrue(failedNotified.get(), "失败必须通知监听器");
        assertTrue(finished.summary().contains("factory boom"), finished.summary());
    }

    /** 未知 runId：不抛异常（worker 里 runs 可能已被清理）。 */
    @Test
    void unknownRunIdIsTolerated() {
        var svc = service();
        assertDoesNotThrow(() -> Defer.within(
            () -> svc.finishRun("missing", result(), 1L, 1, new BacktestJobService.Listener() { })));
    }
}
