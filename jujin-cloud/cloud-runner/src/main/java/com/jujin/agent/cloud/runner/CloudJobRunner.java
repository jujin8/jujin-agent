package com.jujin.agent.cloud.runner;

import com.jujin.agent.cloud.store.PostgresRunJobQueue;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cloud Worker 的 durable run 消费循环。
 *
 * <p>按 {@link CloudJobHandler#kind()} 分发当前已注册的能力（diagnosis/backtest/batch-score/precompute/data-backfill）。领取、心跳、完成/重试由 Postgres 队列负责；领域执行
 * 只走各能力唯一的 service 方法，local inline 与 cloud worker 共享业务实现。
 *
 * <p>Worker 不提供 HTTP/BFF 入口。API 只负责入队；这样 BFF 的 SSE 请求进程不会被
 * 分钟级诊断/回测占用。
 */
public final class CloudJobRunner implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CloudJobRunner.class);
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration HEARTBEAT_EVERY = Duration.ofSeconds(20);
    private static final int MAX_ATTEMPTS = 3;

    private final PostgresRunJobQueue queue;
    private final Map<String, CloudJobHandler> handlers;
    private final String runnerId;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread loop;

    @Inject
    public CloudJobRunner(PostgresRunJobQueue queue, List<CloudJobHandler> handlers) {
        this.queue = queue;
        var byKind = new LinkedHashMap<String, CloudJobHandler>();
        for (var handler : handlers) {
            var previous = byKind.putIfAbsent(handler.kind(), handler);
            if (previous != null) {
                throw new IllegalStateException("重复的 CloudJobHandler kind: " + handler.kind());
            }
        }
        this.handlers = Map.copyOf(byKind);
        this.runnerId = "cloud-runner-" + ProcessHandle.current().pid()
            + "-" + java.util.UUID.randomUUID();
    }

    public synchronized void start() {
        if (loop != null && loop.isAlive()) return;
        running.set(true);
        loop = Thread.ofVirtual().name("cloud-runner").start(this::runLoop);
        LOG.info("[cloud-runner] started id={}", runnerId);
    }

    @Override
    public synchronized void close() {
        running.set(false);
        var t = loop;
        if (t != null) t.interrupt();
        loop = null;
        LOG.info("[cloud-runner] stopped id={}", runnerId);
    }

    private void runLoop() {
        while (running.get()) {
            try {
                var claimed = queue.claim(runnerId, handlers.keySet(), LEASE);
                if (claimed.isEmpty()) {
                    Thread.sleep(500);
                    continue;
                }
                execute(claimed.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException e) {
                LOG.warn("[cloud-runner] claim/execute failed: {}", e.toString());
                try { Thread.sleep(1_000); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void execute(PostgresRunJobQueue.Claimed claimed) {
        var job = claimed.job();
        var handler = handlers.get(job.kind());
        if (handler == null) {
            LOG.warn("[cloud-runner] no handler for kind={} run={}", job.kind(), job.runId());
            queue.fail(job.runId(), runnerId, "no handler for kind " + job.kind());
            return;
        }

        var heartbeat = new Heartbeat(job, handler);
        heartbeat.start();
        try {
            handler.execute(job, claimed.attempts());
            finishOrRetry(handler, job, claimed, null);
        } catch (Throwable e) {
            LOG.warn("[cloud-runner] job failed kind={} run={} attempt={}: {}",
                job.kind(), job.runId(), claimed.attempts(), e.toString());
            finishOrRetry(handler, job, claimed, e);
        } finally {
            heartbeat.close();
        }
    }

    private void finishOrRetry(CloudJobHandler handler, RunJobDispatch.Job job,
                               PostgresRunJobQueue.Claimed claimed, Throwable error) {
        if (handler.terminal(job)) {
            queue.complete(job.runId(), runnerId);
            return;
        }
        if (claimed.attempts() >= MAX_ATTEMPTS) {
            var reason = error == null
                ? "runner 执行结束但领域状态未进入终态（已尝试 " + claimed.attempts() + " 次）"
                : "runner 执行异常：" + error;
            handler.fail(job, reason);
            queue.fail(job.runId(), runnerId, reason);
            return;
        }
        var reason = error == null ? "领域状态未进入终态，准备重试" : error.toString();
        queue.retry(job.runId(), runnerId, Duration.ofSeconds(5), reason);
    }

    private final class Heartbeat {
        private final RunJobDispatch.Job job;
        private final CloudJobHandler handler;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private volatile Thread thread;

        private Heartbeat(RunJobDispatch.Job job, CloudJobHandler handler) {
            this.job = job;
            this.handler = handler;
        }

        private void start() {
            thread = Thread.ofVirtual().name("run-job-heartbeat").start(() -> {
                while (active.get()) {
                    try {
                        Thread.sleep(HEARTBEAT_EVERY.toMillis());
                        if (!active.get()) return;
                        handler.onHeartbeat(job);
                        if (!queue.heartbeat(job.runId(), runnerId, LEASE)) {
                            LOG.warn("[cloud-runner] lease lost run={}", job.runId());
                            return;
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            });
        }

        private void close() {
            active.set(false);
            var t = thread;
            if (t != null) t.interrupt();
        }
    }
}
