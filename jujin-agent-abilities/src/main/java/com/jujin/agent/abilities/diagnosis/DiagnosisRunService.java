package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把"深挖一次"从**工具调用**变成**一次 run**：提交即返回，结果稍后取。
 *
 * <h2>为什么要有它</h2>
 * {@code deep_diagnosis(depth=full)} 现在在工具调用里同步跑完 39 节点 DAG，
 * 一次调用就把一轮对话占住几分钟。这是形态错了，不是性能问题：**一轮有边界**，
 * 超过边界的工作必须另有形态（见 {@code runtime.run}）。
 *
 * <h2>它做的三件事</h2>
 * <ol>
 *   <li><b>立刻返回</b>：落一条 {@code QUEUED} 的 run，把执行丢给虚拟线程，方法马上返回；</li>
 *   <li><b>如实记进度</b>：DAG 的节点事件翻成 run 的 {@code currentStep}，不估剩余时间
 *       （每步耗时能差两个数量级）；</li>
 *   <li><b>终态带原因</b>：异常 → {@code FAILED + 原因}；没拿到结果 → {@code FAILED + 原因}；
 *       线程被中断 → {@code INTERRUPTED}。**绝不返回"看起来正常"的空结论**。</li>
 * </ol>
 *
 * <h2>刻意不做</h2>
 * 取消（要穿透 DAG 线程池，单独一步做）、多只并行（先确认形态被接受）、
 * 自己 push SSE（进度落 run，由 delivery 统一转发）。
 */
public final class DiagnosisRunService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisRunService.class);

    /** run 的领域标识 —— runtime 不认识它，只是字符串。 */
    public static final String KIND = "diagnosis.full";

    private final DiagnosisPort graph;
    private final RunStore runs;
    private final com.jujin.agent.runtime.run.RunCancellations cancellations;

    @Inject
    public DiagnosisRunService(DiagnosisPort graph, RunStore runs,
                               com.jujin.agent.runtime.run.RunCancellations cancellations) {
        this.graph = graph;
        this.runs = runs;
        this.cancellations = cancellations;
    }

    /**
     * 提交一次深挖。**立即返回**（不等诊断结果）。
     *
     * @return 已落盘的 run 快照（状态 {@link RunStatus#QUEUED}）
     */
    public RunHandle submit(String accountId, String code, Market market, String style) {
        var handle = runs.create(KIND, accountId, "深度诊断 " + code);
        var id = handle.id();
        cancellations.arm(id);
        Thread.ofVirtual().name("run-" + id.value()).start(() -> execute(id, accountId, code, market, style));
        return handle;
    }

    /**
     * 主动取消 —— **真的停手**（2026-11-11 起）。
     *
     * <p>先置取消信号，正在跑的 DAG 会在**下一个节点边界**发现并停下（`TaskGraphDriver`）；
     * 已经发出的那次 LLM 调用会跑完，所以粒度是"最多再跑完当前节点"。
     * 若执行方没来得及停，{@link #finishIfActive} 仍会丢弃结果 —— 两层保护。
     * 这样"用户点了停止就不再产出结论"已经成立，而不必去穿透线程与 LLM 调用。
     *
     * @return true = 取消生效；false = 已终态或已不存在
     */
    public boolean cancel(RunId id, String reason) {
        // 先置取消信号，再落状态：执行方在**下一个节点边界**看到它就会停手
        // （粒度是"最多再跑完当前节点"，见 TaskGraphDriver#cancelled）。
        cancellations.cancel(id);
        return runs.cancel(id, reason);
    }

    // ── 执行 ────────────────────────────────────────────────

    private void execute(RunId id, String accountId, String code, Market market, String style) {
        try {
            executeInner(id, accountId, code, market, style);
        } finally {
            // 无论成败都清掉信号：run 是按天累积的，只 arm 不清会在长跑进程里越积越多
            cancellations.clear(id);
        }
    }

    /**
     * 带 run 身份的监听器 —— 图执行侧据此在节点边界检查取消。
     *
     * <p>监听器本来就是"一次 run 一个"，所以身份搭它的便车，不改 {@code DiagnosisPort} 签名。
     */
    private record RunListener(RunId id, DiagnosisEvent.Listener delegate)
        implements DiagnosisEvent.Listener, com.jujin.agent.runtime.run.RunScoped {

        @Override public RunId runId() { return id; }

        @Override public void onEvent(DiagnosisEvent event) {
            if (delegate != null) delegate.onEvent(event);
        }
    }

    private void executeInner(RunId id, String accountId, String code, Market market, String style) {
        long t0 = System.currentTimeMillis();
        try {
            runs.markRunning(id);
            DiagnosisResult r = graph.full(accountId, code, market, style,
                new RunListener(id, progressListener(id)));
            long elapsed = System.currentTimeMillis() - t0;
            if (Thread.currentThread().isInterrupted()) {
                // 诊断本身没抛，但线程被要求停下 —— 这不是失败，是"没跑完"
                finishIfActive(id, RunStatus.INTERRUPTED, null, "run 被中断（进程退出或主动停止）");
                return;
            }
            if (r == null) {
                // 跑了但没结论：这是失败，且必须说清"不是没有风险"
                finishIfActive(id, RunStatus.FAILED, null,
                    "诊断未返回结果（可能数据不足）—— 不算作「没有风险」");
                return;
            }
            finishIfActive(id, RunStatus.SUCCEEDED, DiagnosisSummary.of(r, elapsed), null);
        } catch (RuntimeException | Error e) {
            LOG.warn("[run] 诊断失败 {}：{}", id, e.toString());
            finishIfActive(id, RunStatus.FAILED, null, reasonOf(e));
        }
    }

    /**
     * 只在 run 还"活着"时落终态。
     *
     * <p>取消之后执行体仍会跑完（本期不做真中断），这一层负责**丢弃它的结果**：
     * 读到已终态就什么都不写。读与写之间的极小竞态由 {@code finish} 的迁移校验兜住
     * （它会抛 IllegalStateException），这里吞掉并记一行 —— 结果作废是预期行为，不是故障。
     */
    private void finishIfActive(RunId id, RunStatus status, String summary, String error) {
        if (runs.get(id).map(RunHandle::terminal).orElse(true)) {
            LOG.info("[run] {} 已是终态，丢弃本次执行结果（取消/中断生效）", id);
            return;
        }
        try {
            runs.finish(id, status, summary, error);
        } catch (IllegalStateException e) {
            LOG.info("[run] {} 落终态时状态已变化，丢弃结果：{}", id, e.getMessage());
        }
    }

    /**
     * 节点事件 → run 的当前步骤。
     *
     * <p>{@code progress}（0–100 的估值）**不直接当 stepsDone 用** —— 那是两回事：
     * 步数是事实，百分比是估计。这里用 {@code done} 事件计数，{@code start} 事件更新步骤名。
     */
    private DiagnosisEvent.Listener progressListener(RunId id) {
        var done = new java.util.concurrent.atomic.AtomicInteger();
        return event -> {
            if (event == null || event.status() == null) return;
            try {
                switch (event.status()) {
                    case "start" -> runs.progress(id,
                        event.label() == null ? event.node() : event.label(), done.get());
                    case "done" -> runs.progress(id,
                        event.label() == null ? event.node() : event.label(), done.incrementAndGet());
                    default -> { }
                }
            } catch (RuntimeException e) {
                // 进度写失败不能影响诊断本身
                LOG.debug("[run] 写进度失败 {}：{}", id, e.getMessage());
            }
        };
    }

    private static String reasonOf(Throwable e) {
        String msg = e.getMessage();
        return "诊断失败：" + (msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg);
    }
}
