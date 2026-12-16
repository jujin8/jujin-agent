package com.jujin.agent.scheduler;

import com.jujin.agent.scheduler.port.ScheduleStorePort;
import com.jujin.agent.scheduler.ScheduleStore;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.storage.AccountContext;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.UUID;

/**
 * **到点跑一次 agent** —— 用户定时任务的执行器（MVP）。
 *
 * <h2>语义</h2>
 * 一条 schedule 触发 = 用它的 `prompt` 跑**一轮 agent turn**（与用户在聊天里问同一句话等价，
 * 工具/能力池完全相同），结果落 `schedule_run`。
 *
 * <h2>为什么先不做 IM 投递</h2>
 * 投递是**通道问题**（飞书/企微/桌面），与"任务是否按时跑、结果是否落库"是两件事。
 * MVP 先把"跑 + 存 + 可查"做对；查得到就是最小可用 —— 用户在 Web 里看得到，
 * 之后接通道只是把同一段文本推出去。
 *
 * <h2>失败不吞</h2>
 * 失败写 `last_status=failed` + `last_error`，并记一条 failed run。
 * 静默失败是最糟的：用户以为"每天在看"，其实一周都没产出。
 */
public final class ScheduleRunner implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleRunner.class);

    /** 心跳间隔：远小于僵尸判定阈值（默认 5 分钟），留足余量。 */
    static final long HEARTBEAT_SECONDS = 30;

    /**
     * 无人值守时**唯一**允许的写工具。
     *
     * <p>只放 {@code save_report}：定时任务的价值就是"到点跑完存下来"。
     * 明确**不放** {@code schedule_create} / {@code schedule_cancel} ——
     * 那会让模型在无人监督时给自己加任务，是自我放大回路；
     * 也不放改自选、改画像、重算因子 —— 那些都有人在场的动作。
     */
    static final java.util.Set<String> UNATTENDED_WRITE_TOOLS = java.util.Set.of("save_report");

    /** 定时任务专用会话 id —— 生成与归档必须用同一个规则。 */
    public static String sessionId(String scheduleId) {
        return "schedule-" + scheduleId;
    }

    private final ScheduleStorePort store;
    private final TurnExecution agentTurn;
    private final TurnRunner turns;
    private final PreCondition preCondition;
    private final java.util.concurrent.ScheduledExecutorService heartbeatExec =
        Executors.newScheduledThreadPool(1,
            Thread.ofPlatform().daemon(true).name("schedule-heartbeat").factory());

    /**
     * 关停定时任务的心跳调度器。
     *
     * <p>它和 {@code ScheduleManager.executor} 是两回事：那个负责"到点触发"，
     * 这个只负责给运行中的记录续心跳（僵尸判定靠它）。之前两个都不归任何人关，
     * 后者尤其隐蔽 —— 没有任何 {@code stop()} 会走到它。
     */
    @Override
    public void close() {
        heartbeatExec.shutdownNow();
    }

    @Inject
    public ScheduleRunner(ScheduleStorePort store,
                          TurnExecution agentTurn, TurnRunner turns, PreCondition preCondition) {
        this.store = store;
        // 派生一个**无人值守策略**的实例，而不是直接用注入的单例：
        // 那个单例是交互式对话在用的 permissive()，复用它会让人不在场时
        // 也能新建定时任务、改自选、改画像。
        this.agentTurn = agentTurn.withApprovals(
            com.jujin.agent.effects.ApprovalPolicy.unattended(UNATTENDED_WRITE_TOOLS));
        this.turns = turns;
        this.preCondition = preCondition;
    }

    /**
     * 跑一条 schedule（调用前必须已 claim 成功）。
     *
     * <h2>三段式</h2>
     * <ol>
     *   <li><b>前置条件</b>：不满足就跳过，**不调用模型**（记一条 skipped run）</li>
     *   <li><b>执行</b>：先落 running 行 + 心跳，再跑 agent（崩溃可被扫出）</li>
     *   <li><b>收口</b>：写结果、判定静默、排下一次</li>
     * </ol>
     */
    public String fire(AccountContext account, ScheduleStorePort.Schedule s) {
        return fire(account, s, "local", false);
    }

    /** owner 用于续租；空/未知 owner 时只续运行心跳。 */
    public String fire(AccountContext account, ScheduleStorePort.Schedule s, String leaseOwner) {
        return fire(account, s, leaseOwner, false);
    }

    /**
     * 手动运行：调用方必须已通过 {@code claimManual} 占租约；收口只更新 last_* 并释放租约，
     * 不改变 cron 的 next_fire_at、暂停状态和连续失败计数。
     */
    public String fireManual(AccountContext account, ScheduleStorePort.Schedule s, String owner) {
        return fire(account, s, owner, true);
    }

    private String fire(AccountContext account, ScheduleStorePort.Schedule s,
                        String leaseOwner, boolean manual) {
        String accountId = account.accountId();
        long firedAt = System.currentTimeMillis();
        String runId = "run-" + UUID.randomUUID().toString().substring(0, 8);

        // ── ① 前置条件（便宜的检查，不烧 token）──
        var verdict = preCondition.evaluate(s.condition(), s.lastDataSignature());
        if (!verdict.run()) {
            try {
                store.beginRun(accountId, runId, s.id(), firedAt);
                store.closeRun(accountId, runId, "skipped", true, null, null, true,
                    verdict.reason());
                finishSchedule(accountId, s, leaseOwner, manual,
                    ScheduleStore.nextFireAt(s.cron(), System.currentTimeMillis()), true, null);
            } catch (RuntimeException e) {
                LOG.warn("[schedule] 记录跳过失败 {}: {}", s.id(), e.getMessage());
            }
            LOG.info("[schedule] {} 跳过：{}", s.name(), verdict.reason());
            return "跳过：" + verdict.reason();
        }

        // ── ② 执行 ──
        String text = null, error = null;
        ScheduledFuture<?> hb = null;
        try {
            store.beginRun(accountId, runId, s.id(), firedAt);
            // 心跳：长任务也健康，所以判僵尸看心跳而不是时长
            hb = heartbeatExec.scheduleWithFixedDelay(
                () -> safeHeartbeat(accountId, runId, s.id(), leaseOwner),
                HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);

            String sessionId = sessionId(s.id());
            var ref = new java.util.concurrent.atomic.AtomicReference<TurnExecution.Result>();
            var body = new TurnRunner.Body<TurnExecution.Result>() {
                @Override public TurnExecution.Result run(TurnRunner.Context c) throws Exception {
                    var r = agentTurn.body(account, account.defaultMarket(), s.prompt(), c.events())
                        .run(c);
                    ref.set(r);
                    return r;
                }
            };
            // PROGRAM：定时任务有自己的重试节奏，忙时不参与排队（否则同一任务会在队列里堆叠）
            var turn = turns.run(account.accountId(), sessionId, body, TurnExecution::awaitingTools,
                TurnExecution::failureReason, TurnRunner.Kind.PROGRAM);
            if (!turn.ok()) {
                error = turn.error() == null ? "执行失败" : turn.error();
            } else {
                var r = ref.get();
                text = r == null ? "" : (r.text() == null ? "" : r.text());
            }
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
        } finally {
            if (hb != null) hb.cancel(false);
        }

        // ── ③ 收口：静默判定 + 排下一次 ──
        boolean ok = error == null;
        String resultHash = ok ? hashOf(text) : null;
        String dataSig = preCondition.dataSignature();
        // **静默 = 数据没变**，不是"文本没变"。LLM 每次措辞都不同，
        // 用结果文本比"有没有变化"永远不成立（实测两轮同样的数据，措辞就不一样）。
        boolean dataUnchanged = s.lastDataSignature() != null
            && dataSig.equals(s.lastDataSignature());
        boolean silent = ok && s.silentWhenUnchanged() && dataUnchanged;
        long now = System.currentTimeMillis();
        int nextFailureCount = ok ? 0 : s.failureCount() + 1;
        long next = ok ? ScheduleStore.nextFireAt(s.cron(), now)
            : ScheduleStore.retryAt(nextFailureCount, now);
        try {
            store.closeRun(accountId, runId, ok ? "ok" : "failed", ok, text, error, silent, null);
            // 失败运行不能污染“上次成功数据签名”：否则重试成功时会因签名相同被误判静默。
            if (ok) store.setFingerprints(accountId, s.id(), resultHash, dataSig);
            finishSchedule(accountId, s, leaseOwner, manual, next, ok, error);
        } catch (RuntimeException e) {
            LOG.warn("[schedule] 记录结果失败 {}: {}", s.id(), e.getMessage());
        }

        if (!ok) {
            if (manual) {
                LOG.warn("[schedule] 手动运行 {} 失败: {}", s.name(), error);
                return "失败：" + error;
            }
            boolean disabled = nextFailureCount >= ScheduleStore.MAX_CONSECUTIVE_FAILURES;
            LOG.warn("[schedule] {} 失败（连续 {} 次{}）: {}", s.name(), nextFailureCount,
                disabled ? "，已自动停用" : "，退避后重试", error);
            return "失败：" + error;
        }
        if (silent) {
            LOG.info("[schedule] {} 完成但结果无变化（静默）", s.name());
        } else {
            LOG.info("[schedule] {} 完成（{} 字），下次 {}", s.name(),
                text == null ? 0 : text.length(), next > 0 ? Instant.ofEpochMilli(next) : "未排期");
        }
        return text;
    }

    private void finishSchedule(String accountId, ScheduleStorePort.Schedule schedule, String owner,
                                boolean manual, long nextFireAt, boolean ok, String error) {
        if (manual) {
            store.finishManual(accountId, schedule.id(), owner, ok, error);
        } else if (owner == null || owner.isBlank() || "manual".equals(owner)) {
            store.finish(accountId, schedule.id(), nextFireAt, ok, error);
        } else {
            store.finish(accountId, schedule.id(), owner, nextFireAt, ok, error);
        }
    }

    private void safeHeartbeat(String accountId, String runId, String scheduleId, String owner) {
        try {
            store.heartbeat(accountId, runId);
            if (owner != null && !owner.isBlank()) {
                store.renewLease(accountId, scheduleId, owner, ScheduleLoop.LEASE_TTL_MS);
            }
        } catch (RuntimeException e) {
            LOG.debug("[schedule] 心跳失败 {}: {}", runId, e.getMessage());
        }
    }

    /** 结果指纹（比对"有没有实质变化"）：去空白后取 SHA-1 前 16 位。 */
    static String hashOf(String text) {
        if (text == null) return "";
        try {
            var md = java.security.MessageDigest.getInstance("SHA-1");
            byte[] h = md.digest(text.replaceAll("\\s+", "").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

}
