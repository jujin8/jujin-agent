package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStorePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 一轮的心跳与"卡住"看门狗 —— 从 {@link TurnRunner} 抽出的时间维度。
 *
 * <p>两件事必须一起做：心跳让 {@code live} 不因长时间无事件而过期；看门狗在
 * <b>还活着但长时间没有实质进展</b>时主动推一条事件。客户端只能看见事件流，
 * "没有事件"在流里就是沉默 —— 沉默没法显示成"可能卡住了"，得有人主动说。
 *
 * <p>每一段卡住只推一次（恢复进展后再卡才会再推），否则每 15 秒一条，比不提示更烦。
 */
final class TurnHeartbeat implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TurnHeartbeat.class);

    private final SessionStorePort store;
    private final TurnLeaseStore leases;
    private final long heartbeatMs;
    private final long stallMs;
    private final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "turn-heartbeat");
            t.setDaemon(true);
            return t;
        });

    TurnHeartbeat(SessionStorePort store, TurnLeaseStore leases, long heartbeatMs, long stallMs) {
        this.store = store;
        this.leases = leases;
        this.heartbeatMs = Math.max(1, heartbeatMs);
        this.stallMs = Math.max(0, stallMs);
    }

    /** 开一条心跳：写 recorder + 续租约 + 跑看门狗。返回的句柄必须在收尾时 cancel。 */
    ScheduledFuture<?> start(SessionRecorder recorder, SessionKey key, long generation) {
        return scheduler.scheduleAtFixedRate(() -> {
            try {
                recorder.heartbeat();
                leases.heartbeat(key, generation);
                watchStall(recorder, key.accountId(), key.sessionId());
            } catch (RuntimeException ignored) {
                // 心跳失败不影响执行
            }
        }, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 零事件看门狗：**还活着但长时间没有实质进展**时，推一条事件告诉客户端。
     *
     * <p>为什么由心跳线程做：客户端只能看见事件流，而"没有事件"在流里就是沉默 ——
     * 沉默没法显示成"可能卡住了"。所以得有人主动说一句。
     *
     * <p>每一段卡住只推一次（恢复进展后再卡才会再推），否则每 15 秒一条，比不提示更烦。
     */
    void watchStall(SessionRecorder recorder, String accountId, String sessionId) {
        if (stallMs <= 0) return;
        long idle = store.idleMs(accountId, sessionId, System.currentTimeMillis());
        var key = SessionKey.of(accountId, sessionId);
        if (idle < 0) return;
        if (idle < stallMs) {
            leases.clearStall(key);
            return;
        }
        if (!leases.markStall(key)) return;       // 这一段已经报过
        LOG.warn("会话 {} 已有 {}s 没有任何进展（工具/模型可能卡住）", sessionId, idle / 1000);
        recorder.progress("turn_stalled", java.util.Map.of(
            "idleMs", idle,
            "idleSeconds", idle / 1000,
            "hint", "可以用 /stop 中止这一轮，或等它自己超时"));
    }

    /** 关停心跳调度器（那个线程是本对象开的）。 */
    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
