package com.jujin.agent.analysis.event;

import com.jujin.agent.quant.score.BatchScoringService;
import com.jujin.agent.quant.factor.PrecomputeGlobals;
import com.jujin.freeway.ioc.event.EventBus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进度事件发布器 — 轮询式采样 + 节流发布（每 2s）。
 *
 * <p>预计算/批量评分内部用静态进度表（{@link PrecomputeGlobals}）更新进度，
 * 消费端此前只能轮询 status 端点。本发布器把变化采样为
 * {@link AnalysisEvents.PrecomputeProgress} / {@link AnalysisEvents.BatchStatusChanged}
 * 事件推给 EventBus（SSE 实时化），自身不侵入 strategy 模块（零改动）。
 *
 * <p>节流天然成立：2s 采样 + 仅值变化时发布（5000 股逐股进度降为 ~秒级）。
 */
public final class ProgressEventsPublisher implements AutoCloseable {

    private static final long SAMPLE_INTERVAL_MS = 2000;
    private static final List<String> PRECOMPUTE_STEPS = List.of("factor", "tech");

    private final EventBus bus;
    private final BatchScoringService batchService;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private volatile Thread thread;

    public ProgressEventsPublisher(EventBus bus, BatchScoringService batchService) {
        this.bus = bus;
        this.batchService = batchService;
    }

    /** 启动采样线程（虚拟线程，常驻；服务关闭时经 {@link #close()} 停止）。 */
    public void start() {
        var lastPrecompute = new HashMap<String, String>();
        var lastBatch = new java.util.concurrent.atomic.AtomicReference<String>();

        thread = Thread.ofVirtual().name("progress-events").start(() -> {
            while (running.get()) {
                try {
                    Thread.sleep(SAMPLE_INTERVAL_MS);
                } catch (InterruptedException e) {
                    break;
                }
                try {
                    // 预计算进度: 值变化才发布
                    for (String kind : PRECOMPUTE_STEPS) {
                        var s = PrecomputeGlobals.step(kind);
                        String key = kind + ":" + s.running + ":" + s.done + ":" + s.total;
                        if (!key.equals(lastPrecompute.get(kind))) {
                            lastPrecompute.put(kind, key);
                            if (s.running) {
                                bus.publishEvent(new AnalysisEvents.PrecomputeProgress(kind, s.done, s.total));
                            }
                        }
                    }
                    // 批量评分状态: running/status 变化才发布
                    var status = batchService.getLastStatus();
                    String state = batchService.isRunning() + ":"
                        + (status != null ? status.status() : "idle") + ":"
                        + (status != null ? status.totalScored() : 0);
                    if (!state.equals(lastBatch.get())) {
                        lastBatch.set(state);
                        bus.publishEvent(new AnalysisEvents.BatchStatusChanged(batchService.isRunning(),
                            status != null ? status.status() : "idle",
                            status != null ? status.totalScored() : 0));
                    }
                } catch (Exception ignored) {
                    // 采样异常不影响采样线程
                }
            }
        });
    }

    @Override
    public void close() {
        running.set(false);
        if (thread != null) thread.interrupt();
    }
}
