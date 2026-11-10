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

    @Inject
    public DiagnosisRunService(DiagnosisPort graph, RunStore runs) {
        this.graph = graph;
        this.runs = runs;
    }

    /**
     * 提交一次深挖。**立即返回**（不等诊断结果）。
     *
     * @return 已落盘的 run 快照（状态 {@link RunStatus#QUEUED}）
     */
    public RunHandle submit(String accountId, String code, Market market, String style) {
        var handle = runs.create(KIND, accountId, "深度诊断 " + code);
        var id = handle.id();
        Thread.ofVirtual().name("run-" + id.value()).start(() -> execute(id, accountId, code, market, style));
        return handle;
    }

    // ── 执行 ────────────────────────────────────────────────

    private void execute(RunId id, String accountId, String code, Market market, String style) {
        long t0 = System.currentTimeMillis();
        try {
            runs.markRunning(id);
            DiagnosisResult r = graph.full(accountId, code, market, style, progressListener(id));
            long elapsed = System.currentTimeMillis() - t0;
            if (Thread.currentThread().isInterrupted()) {
                // 诊断本身没抛，但线程被要求停下 —— 这不是失败，是"没跑完"
                runs.finish(id, RunStatus.INTERRUPTED, null, "run 被中断（进程退出或主动停止）");
                return;
            }
            if (r == null) {
                // 跑了但没结论：这是失败，且必须说清"不是没有风险"
                runs.finish(id, RunStatus.FAILED, null, "诊断未返回结果（可能数据不足）—— 不算作「没有风险」");
                return;
            }
            runs.finish(id, RunStatus.SUCCEEDED, DiagnosisSummary.of(r, elapsed), null);
        } catch (RuntimeException | Error e) {
            LOG.warn("[run] 诊断失败 {}：{}", id, e.toString());
            runs.finish(id, RunStatus.FAILED, null, reasonOf(e));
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
