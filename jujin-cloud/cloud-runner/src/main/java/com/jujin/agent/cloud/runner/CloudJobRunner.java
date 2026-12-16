package com.jujin.agent.cloud.runner;

import com.jujin.agent.cloud.store.job.PostgresRunJobQueue;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cloud Runner 的 durable run 消费循环。
 *
 * <p>按 {@link CloudJobHandler#kind()} 分发当前已注册的能力（cloud 只有 diagnosis）。领取、心跳、完成/重试由 Postgres 队列负责；领域执行
 * 只走各能力唯一的 service 方法，local inline 与 cloud runner 共享业务实现。
 *
 * <p>Runner 不提供 HTTP/BFF 入口。API 只负责入队；这样 BFF 的 SSE 请求进程不会被
 * 分钟级诊断/回测占用。
 */
public final class CloudJobRunner implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CloudJobRunner.class);
    private static final Duration LEASE = Duration.ofMinutes(2);
    private static final Duration HEARTBEAT_EVERY = Duration.ofSeconds(20);
    private static final int MAX_ATTEMPTS = 3;
    /** 失租并 interrupt 后等待协作式停手的最长时间；超过则放弃 join，避免阻塞消费循环。 */
    private static final Duration LEASE_LOST_GRACE = Duration.ofSeconds(1);

    private final PostgresRunJobQueue queue;
    private final Map<String, CloudJobHandler> handlers;
    private final String runnerId;
    private final Duration lease;
    private final Duration heartbeatEvery;
    private final int maxAttempts;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread loop;

    @Inject
    public CloudJobRunner(PostgresRunJobQueue queue, List<CloudJobHandler> handlers) {
        this(queue, handlers, LEASE, HEARTBEAT_EVERY, MAX_ATTEMPTS);
    }

    /** 测试用：缩短心跳/租约等待，避免等 20s；生产默认构造不变。 */
    CloudJobRunner(PostgresRunJobQueue queue, List<CloudJobHandler> handlers,
                   Duration lease, Duration heartbeatEvery) {
        this(queue, handlers, lease, heartbeatEvery, MAX_ATTEMPTS);
    }

    CloudJobRunner(PostgresRunJobQueue queue, List<CloudJobHandler> handlers,
                   Duration lease, Duration heartbeatEvery, int maxAttempts) {
        this.queue = queue;
        this.lease = lease;
        this.heartbeatEvery = heartbeatEvery;
        this.maxAttempts = Math.max(1, maxAttempts);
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
                var claimed = queue.claim(runnerId, handlers.keySet(), lease);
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

    private void execute(PostgresRunJobQueue.Claimed claimed) throws InterruptedException {
        var job = claimed.job();
        var taskLease = new RunLease(runnerId, claimed.attempts());
        var handler = handlers.get(job.kind());
        if (handler == null) {
            LOG.warn("[cloud-runner] no handler for kind={} run={}", job.kind(), job.runId());
            if (!queue.fail(job.runId(), taskLease, "no handler for kind " + job.kind())) {
                LOG.warn("[cloud-runner] queue fail rejected (lease lost/attempt stale) run={}",
                    job.runId());
            }
            return;
        }

        // handler 在独立虚拟线程里执行：心跳丢租约时中断的是它，消费循环线程的中断标志
        // 不会被污染（否则 runLoop 会把整个消费循环打死）。
        var jobError = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var jobThreadRef = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var started = new java.util.concurrent.CountDownLatch(1);
        var jobThread = Thread.ofVirtual().name("run-job-" + job.runId().value()).start(() -> {
            jobThreadRef.set(Thread.currentThread());
            started.countDown();
            try {
                handler.execute(job, taskLease);
            } catch (Throwable e) {
                jobError.set(e);
            }
        });
        try {
            started.await();
        } catch (InterruptedException e) {
            jobThread.interrupt();
            throw e;
        }
        var heartbeat = new Heartbeat(job, handler, jobThreadRef, taskLease);
        heartbeat.start();
        try {
            try {
                awaitJob(jobThread, heartbeat, job);
            } catch (InterruptedException e) {
                jobThread.interrupt();
                throw e;
            }
        } finally {
            // 停掉心跳并等它落定 leaseLost，避免“刚检查完 false 心跳才报失租”的宽窗口。
            heartbeat.close();
        }
        if (heartbeat.leaseLost()) {
            // 失租后旧 worker 不得写共享终态：不 complete/retry/fail，不调 handler.fail。
            LOG.warn("[cloud-runner] lease lost, skip finish/retry kind={} run={}",
                job.kind(), job.runId());
            if (jobThread.isAlive()) {
                LOG.warn("[cloud-runner] handler ignored interrupt after lease lost; "
                    + "abandoned job thread kind={} run={}", job.kind(), job.runId());
            }
            if (jobError.get() != null) {
                LOG.info("[cloud-runner] 失租后忽略 job 异常 run={}: {}",
                    job.runId(), jobError.get().toString());
            }
            return;
        }
        var error = jobError.get();
        if (error != null) {
            LOG.warn("[cloud-runner] job failed kind={} run={} attempt={}: {}",
                job.kind(), job.runId(), claimed.attempts(), error.toString());
        }
        finishOrRetry(handler, job, claimed, error, taskLease);
    }


    /**
     * 等 handler 执行线程结束；失租后最多再等 {@link #LEASE_LOST_GRACE} 让协作式取消生效。
     * handler 若忽略中断，直接放弃等待让消费循环继续处理后续 job（该 job 租约已丢，
     * 不会再由本 worker 写终态）。
     */
    private void awaitJob(Thread jobThread, Heartbeat heartbeat, RunJobDispatch.Job job)
            throws InterruptedException {
        while (jobThread.isAlive()) {
            jobThread.join(100);
            if (!heartbeat.leaseLost()) continue;
            long deadline = System.nanoTime() + LEASE_LOST_GRACE.toNanos();
            while (jobThread.isAlive() && System.nanoTime() < deadline) {
                jobThread.join(50);
            }
            if (jobThread.isAlive()) {
                LOG.warn("[cloud-runner] handler still running after interrupt, stop waiting "
                    + "kind={} run={}", job.kind(), job.runId());
            }
            return;
        }
    }

    private void finishOrRetry(CloudJobHandler handler, RunJobDispatch.Job job,
                               PostgresRunJobQueue.Claimed claimed, Throwable error,
                               RunLease taskLease) {
        if (handler.terminal(job)) {
            if (!queue.complete(job.runId(), taskLease)) {
                LOG.warn("[cloud-runner] queue complete rejected (lease lost/attempt stale) "
                    + "kind={} run={}", job.kind(), job.runId());
            }
            return;
        }
        if (claimed.attempts() >= maxAttempts) {
            var reason = error == null
                ? "runner 执行结束但领域状态未进入终态（已尝试 " + claimed.attempts() + " 次）"
                : "runner 执行异常：" + error;
            handler.fail(job, reason, taskLease);
            if (!queue.fail(job.runId(), taskLease, reason)) {
                LOG.warn("[cloud-runner] queue fail rejected (lease lost/attempt stale) "
                    + "kind={} run={}", job.kind(), job.runId());
            }
            return;
        }
        var reason = error == null ? "领域状态未进入终态，准备重试" : error.toString();
        if (!queue.retry(job.runId(), taskLease, Duration.ofSeconds(5), reason)) {
            LOG.warn("[cloud-runner] queue retry rejected (lease lost/attempt stale) "
                + "kind={} run={}", job.kind(), job.runId());
        }
    }

    private final class Heartbeat {
        private final RunJobDispatch.Job job;
        private final CloudJobHandler handler;
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final AtomicBoolean leaseLost = new AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicReference<Thread> jobThread;
        private final RunLease taskLease;
        private volatile Thread thread;

        private Heartbeat(RunJobDispatch.Job job, CloudJobHandler handler,
                          java.util.concurrent.atomic.AtomicReference<Thread> jobThread,
                          RunLease taskLease) {
            this.job = job;
            this.handler = handler;
            this.jobThread = jobThread;
            this.taskLease = taskLease;
        }

        private boolean leaseLost() {
            return leaseLost.get();
        }

        private void start() {
            thread = Thread.ofVirtual().name("run-job-heartbeat").start(this::loop);
        }

        private void loop() {
            while (active.get()) {
                try {
                    Thread.sleep(heartbeatEvery.toMillis());
                    if (!active.get()) return;
                    if (!queue.heartbeat(job.runId(), taskLease, lease)) {
                        leaseLost.set(true);
                        LOG.warn("[cloud-runner] lease lost run={}", job.runId());
                        // best-effort 通知 handler 协作式停手，再中断执行线程。
                        try {
                            handler.onLeaseLost(job);
                        } catch (RuntimeException e) {
                            LOG.warn("[cloud-runner] onLeaseLost failed run={}: {}",
                                job.runId(), e.getMessage());
                        }
                        var jt = jobThread.get();
                        if (jt != null) jt.interrupt();
                        return;
                    }
                    // handler 钩子失败不能跳过租约续期：否则 handler 持续异常会让租约过期被别的副本接管。
                    try {
                        handler.onHeartbeat(job);
                    } catch (RuntimeException e) {
                        LOG.warn("[cloud-runner] onHeartbeat failed run={}: {}",
                            job.runId(), e.getMessage());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (RuntimeException e) {
                    LOG.warn("[cloud-runner] heartbeat failed run={}: {}",
                        job.runId(), e.getMessage());
                }
            }
        }

        private void close() {
            active.set(false);
            var t = thread;
            if (t != null) {
                t.interrupt();
                try {
                    t.join(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
