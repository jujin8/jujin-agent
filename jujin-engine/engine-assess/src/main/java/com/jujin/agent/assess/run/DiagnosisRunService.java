package com.jujin.agent.assess.run;

import com.jujin.agent.assess.agent.AgentDiagnosis;
import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.engine.DiagnosisPort;
import com.jujin.agent.runtime.evidence.EvidenceLedger;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.run.RunHandle;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.agent.runtime.run.RunJobDispatch;
import com.jujin.agent.runtime.run.RunJobSubmissionPort;
import com.jujin.agent.runtime.run.RunLease;
import com.jujin.agent.runtime.run.RunStatus;
import com.jujin.agent.runtime.run.RunStore;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.object.ObjectStoragePort;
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
    /** agent 模式（PM 自主选择节点）的 run 标识；与固定 DAG 的 full 分开。 */
    public static final String KIND_AGENT = "diagnosis.agent";

    private final DiagnosisPort graph;
    private final RunStore runs;
    private final com.jujin.agent.runtime.run.RunCancellations cancellations;

    /** 结果全文对象：{@code runs/<runId>.md}；null = 测试/未装配，不写全文。 */
    private final ObjectStoragePort objects;

    /** durable queue（cloud）或 INLINE（local）；不能为 null。 */
    private final RunJobDispatch dispatcher;
    /** cloud 原子 run+queue 提交；local 返回空并回退到 inline。 */
    private final RunJobSubmissionPort submissions;
    /** agent 模式执行器；延迟取，避免容器构造期拉入尚未发布完的 Analyst 扩展。 */
    private final java.util.function.Supplier<AgentDiagnosis> agentSupplier;

    /** 单次 get_task_result 默认返回的字符数。 */
    public static final int DEFAULT_RESULT_PAGE_CHARS = 4_000;
    /** 单次 get_task_result 允许的最大字符数；超出由调用方分页，不把全文塞回上下文。 */
    public static final int MAX_RESULT_PAGE_CHARS = 8_000;
    public static final String RESULT_BUCKET = "runs";

    /** 生产装配用：AgentDiagnosis 延迟到真正提交 agent 诊断时再取。 */
    public DiagnosisRunService(DiagnosisPort graph, RunStore runs,
                               com.jujin.agent.runtime.run.RunCancellations cancellations,
                               ObjectStoragePort objects, RunJobDispatch dispatcher,
                               RunJobSubmissionPort submissions,
                               java.util.function.Supplier<AgentDiagnosis> agentSupplier) {
        this.graph = graph;
        this.runs = runs;
        this.cancellations = cancellations;
        this.objects = objects;
        this.dispatcher = dispatcher == null ? RunJobDispatch.INLINE : dispatcher;
        this.submissions = submissions == null ? RunJobSubmissionPort.INLINE : submissions;
        this.agentSupplier = agentSupplier;
    }

    /** 测试/显式注入：直接给已构造的 AgentDiagnosis。 */
    public DiagnosisRunService(DiagnosisPort graph, RunStore runs,
                               com.jujin.agent.runtime.run.RunCancellations cancellations,
                               ObjectStoragePort objects, RunJobDispatch dispatcher,
                               RunJobSubmissionPort submissions,
                               AgentDiagnosis agent) {
        this(graph, runs, cancellations, objects, dispatcher, submissions, () -> agent);
    }

    /** 测试/离线构造：不写全文，get_task_result 回退到 run.summary。 */
    public DiagnosisRunService(DiagnosisPort graph, RunStore runs,
                               com.jujin.agent.runtime.run.RunCancellations cancellations,
                               ObjectStoragePort objects) {
        this(graph, runs, cancellations, objects, RunJobDispatch.INLINE,
            RunJobSubmissionPort.INLINE, (java.util.function.Supplier<AgentDiagnosis>) null);
    }

    /** 显式 dispatcher 构造：主要供 dispatch 契约测试使用。 */
    public DiagnosisRunService(DiagnosisPort graph, RunStore runs,
                               com.jujin.agent.runtime.run.RunCancellations cancellations,
                               ObjectStoragePort objects, RunJobDispatch dispatcher) {
        this(graph, runs, cancellations, objects, dispatcher, RunJobSubmissionPort.INLINE, (java.util.function.Supplier<AgentDiagnosis>) null);
    }

    public DiagnosisRunService(DiagnosisPort graph, RunStore runs,
                               com.jujin.agent.runtime.run.RunCancellations cancellations) {
        this(graph, runs, cancellations, null, RunJobDispatch.INLINE,
            RunJobSubmissionPort.INLINE, (java.util.function.Supplier<AgentDiagnosis>) null);
    }

    /**
     * 提交一次深挖。**立即返回**（不等诊断结果）。
     *
     * @return 已落盘的 run 快照（状态 {@link RunStatus#QUEUED}）
     */
    public RunHandle submit(String accountId, String code, Market market, String style) {
        var targetMarket = market == null ? Market.CN : market;
        var payload = new java.util.LinkedHashMap<String, String>();
        payload.put("code", code);
        payload.put("market", targetMarket.name());
        if (style != null && !style.isBlank()) payload.put("style", style);

        // cloud：run 行与 queue 行必须在同一个 PostgreSQL transaction 里落盘。
        try {
            var durable = submissions.submit(new RunJobSubmissionPort.Submission(
                KIND, accountId == null ? "" : accountId, "深度诊断 " + code, payload));
            if (durable.isPresent()) {
                var handle = durable.get();
                LOG.info("[run] {} 已原子提交 durable queue", handle.id());
                return handle;
            }
        } catch (RuntimeException e) {
            // 事务失败时 run 行也不存在；不能假装提交成功，更不能退回 API 线程执行。
            LOG.error("[run] durable submission 失败：{}", e.toString());
            throw new IllegalStateException("任务队列不可用，诊断未提交："
                + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
        }

        // local/单进程：没有 durable submitter 时回退到原 run + 虚拟线程语义。
        var handle = runs.create(KIND, accountId, "深度诊断 " + code);
        var id = handle.id();
        cancellations.arm(id);
        try {
            if (dispatcher.enqueue(new RunJobDispatch.Job(id, KIND,
                    accountId == null ? "" : accountId, payload))) {
                LOG.info("[run] {} 已提交 durable queue", id);
                return handle;
            }
        } catch (RuntimeException e) {
            LOG.error("[run] {} 提交 durable queue 失败：{}", id, e.toString());
            cancellations.clear(id);
            finishIfActive(id, RunStatus.FAILED, null,
                "任务队列不可用：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return runs.get(id).orElse(handle);
        }

        Thread.ofVirtual().name("run-" + id.value())
            .start(() -> execute(id, accountId, code, targetMarket, style));
        return handle;
    }

    /**
     * 提交一次 agent 模式诊断（PM 自主选择问谁）。**立即返回**；结果用同一个
     * {@code get_task_status/get_task_result} 读取。
     *
     * <p>agent 模式不走 durable queue：它依赖本进程的 thinking 模型与联网工具，
     * 目前只支持 local（由 DiagnosisAbility 的 HostProfile 闸住）。
     */
    public RunHandle submitAgent(String accountId, String code, Market market, String style,
                                 java.util.function.BiConsumer<ToolRegistry, EvidenceLedger> extraTools) {
        if (agentSupplier == null || agentSupplier.get() == null) {
            throw new IllegalStateException("agent 模式诊断未装配（缺少 AgentDiagnosis）。");
        }
        var targetMarket = market == null ? Market.CN : market;
        var handle = runs.create(KIND_AGENT, accountId, "Agent 诊断 " + code);
        var id = handle.id();
        if (cancellations != null) cancellations.arm(id);
        Thread.ofVirtual().name("run-agent-" + id.value())
            .start(() -> executeAgent(id, accountId, code, targetMarket, style, extraTools));
        return handle;
    }

    private void executeAgent(RunId id, String accountId, String code, Market market, String style,
                              java.util.function.BiConsumer<ToolRegistry, EvidenceLedger> extraTools) {
        try {
            executeAgentInner(id, accountId, code, market, style, extraTools);
        } finally {
            if (cancellations != null) cancellations.clear(id);
        }
    }

    private void executeAgentInner(RunId id, String accountId, String code, Market market,
                                   String style,
                                   java.util.function.BiConsumer<ToolRegistry, EvidenceLedger> extraTools) {
        long t0 = System.currentTimeMillis();
        try {
            runs.markRunning(id);
            var agent = agentSupplier == null ? null : agentSupplier.get();
            if (agent == null) throw new IllegalStateException("agent 模式诊断未装配");
            DiagnosisResult r = agent.diagnose(accountId, code, market,
                new RunListener(id, progressListener(id)), style, extraTools);
            long elapsed = System.currentTimeMillis() - t0;
            if (Thread.currentThread().isInterrupted()) {
                finishIfActive(id, RunStatus.INTERRUPTED, null, "run 被中断（进程退出或主动停止）");
                return;
            }
            if (r == null) {
                finishIfActive(id, RunStatus.FAILED, null,
                    "agent 诊断未返回结果（可能数据不足）—— 不算作「没有风险」");
                return;
            }
            String full = DiagnosisFullReport.of(r, elapsed);
            storeFullResult(accountId, id, full);
            if (!finishIfActive(id, RunStatus.SUCCEEDED,
                    DiagnosisSummary.of(r, elapsed), null)) {
                deleteFullResult(accountId, id);
            }
        } catch (RuntimeException | Error e) {
            LOG.warn("[run] agent 诊断失败 {}：{}", id, e.toString());
            finishIfActive(id, RunStatus.FAILED, null, reasonOf(e));
        }
    }

    /**
     * Worker 从 durable queue 取到 job 后调用的唯一入口。
     *
     * <p>若 run 已被用户取消/其它 worker 终态化，直接返回，不重复执行。
     * 执行本身仍是同一条 {@link #execute} 路径，因此进度、取消和终态语义不变。
     */
    public void executeQueued(RunId id, String accountId, String code, Market market, String style) {
        executeQueued(id, accountId, code, market, style, null, () -> false);
    }

    /**
     * 带“已失租/放弃”探针的 queue 执行入口（本地/测试/兼容旧调用）。
     */
    public void executeQueued(RunId id, String accountId, String code, Market market, String style,
                              java.util.function.BooleanSupplier abandoned) {
        executeQueued(id, accountId, code, market, style, null, abandoned);
    }

    /**
     * 带执行租约凭据 + “已失租/放弃”探针的 queue 执行入口（Cloud Runner 用）。
     *
     * <p>失租后旧 worker 不能再写共享终态（新 owner 可能已经在跑同一个 run）：
     * {@code abandoned} 为 true 时进入不 markRunning、不执行；执行中/返回后/异常分支
     * 都不调 {@code finishIfActive}，也不写对象存储结果（已写则删）。
     * 即使探针检查与写终态之间刚好发生失租，经 {@code lease} 的条件终态写也会
     * 在数据库层拒绝旧 worker 的写入，返回 {@code false} 并丢弃结果。
     */
    public void executeQueued(RunId id, String accountId, String code, Market market, String style,
                              RunLease lease, java.util.function.BooleanSupplier abandoned) {
        var isAbandoned = abandoned == null
            ? (java.util.function.BooleanSupplier) () -> false : abandoned;
        if (isAbandoned.getAsBoolean()) {
            LOG.info("[run] {} 已失租/放弃，跳过执行（不写共享状态）", id);
            return;
        }
        var found = runs.get(id);
        if (found.isEmpty() || found.get().terminal()) {
            LOG.info("[run] {} 已是终态或不存在，跳过 queue job", id);
            return;
        }
        cancellations.arm(id);
        execute(id, accountId, code, market, style, lease, isAbandoned);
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
    public boolean cancel(RunId id, String accountId, String reason) {
        // 账户归属先于取消信号：别人的 runId 不能靠猜来停掉。
        var owned = runs.get(id).filter(h -> accountId != null && accountId.equals(h.accountId()));
        if (owned.isEmpty()) return false;
        // 先置取消信号，再落状态：执行方在**下一个节点边界**看到它就会停手
        // （粒度是"最多再跑完当前节点"，见 TaskGraphDriver#cancelled）。
        cancellations.cancel(id);
        return runs.cancel(id, reason);
    }

    /**
     * 只置本地取消信号、**不写 runs 共享状态**（Cloud Runner 失租时用）。
     *
     * <p>失租后新 owner 可能已在跑同一个 run；旧 worker 不能落 CANCELLED 覆盖共享终态，
     * 只能让本进程的 DAG 在下一个节点边界停下。账户归属仍校验，避免猜 runId 停别人的 run。
     *
     * @return true = 本次首次置位取消信号；false = 无权限/已置位
     */
    public boolean signalCancelLocal(RunId id, String accountId) {
        var owned = runs.get(id).filter(h -> accountId != null && accountId.equals(h.accountId()));
        if (owned.isEmpty()) return false;
        return cancellations.cancel(id);
    }

    // ── 执行 ────────────────────────────────────────────────

    private void execute(RunId id, String accountId, String code, Market market, String style) {
        execute(id, accountId, code, market, style, null, () -> false);
    }

    private void execute(RunId id, String accountId, String code, Market market, String style,
                         RunLease lease, java.util.function.BooleanSupplier abandoned) {
        try {
            executeInner(id, accountId, code, market, style, lease, abandoned);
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

    private void executeInner(RunId id, String accountId, String code, Market market, String style,
                              RunLease lease, java.util.function.BooleanSupplier abandoned) {
        long t0 = System.currentTimeMillis();
        try {
            if (abandoned.getAsBoolean()) {
                LOG.info("[run] {} 已失租/放弃，不 markRunning/不执行", id);
                return;
            }
            runs.markRunning(id);
            DiagnosisResult r = graph.full(accountId, code, market, style,
                new RunListener(id, progressListener(id)));
            long elapsed = System.currentTimeMillis() - t0;
            if (abandoned.getAsBoolean()) {
                LOG.info("[run] {} 执行期间失租/放弃，丢弃结果且不写共享终态", id);
                return;
            }
            if (Thread.currentThread().isInterrupted()) {
                // 诊断本身没抛，但线程被要求停下 —— 这不是失败，是"没跑完"
                finishIfActive(id, RunStatus.INTERRUPTED, null,
                    "run 被中断（进程退出或主动停止）", lease);
                return;
            }
            if (r == null) {
                // 跑了但没结论：这是失败，且必须说清"不是没有风险"
                finishIfActive(id, RunStatus.FAILED, null,
                    "诊断未返回结果（可能数据不足）—— 不算作「没有风险」", lease);
                return;
            }
            String full = DiagnosisFullReport.of(r, elapsed);
            if (abandoned.getAsBoolean()) {
                LOG.info("[run] {} 失租/放弃，不写结果对象与终态", id);
                return;
            }
            // 先写全文、再落终态：客户端看到 SUCCEEDED 时对象已经可读。
            // 若终态被取消/中断/失租抢先，删除这份孤儿全文（resultPage 也不会读非成功态）。
            storeFullResult(accountId, id, full);
            if (abandoned.getAsBoolean()) {
                deleteFullResult(accountId, id);
                LOG.info("[run] {} 写结果后失租/放弃，已清理结果对象且不写终态", id);
                return;
            }
            if (!finishIfActive(id, RunStatus.SUCCEEDED,
                    DiagnosisSummary.of(r, elapsed), null, lease)) {
                deleteFullResult(accountId, id);
            }
        } catch (RuntimeException | Error e) {
            if (abandoned.getAsBoolean()) {
                LOG.info("[run] {} 失租/放弃后忽略执行异常且不写终态：{}", id, e.toString());
                return;
            }
            LOG.warn("[run] 诊断失败 {}：{}", id, e.toString());
            finishIfActive(id, RunStatus.FAILED, null, reasonOf(e), lease);
        }
    }

    /**
     * 取一页完整结果。
     *
     * <p>先读对象存储里的全文；旧 run/对象写失败时回退到 run.summary（并明确标注
     * "只有摘要"）。不把全文一次返回：默认 4k，上限 8k，余下用 nextOffset 继续。
     */
    public String resultPage(RunId id, String accountId, int offset, int maxChars) {
        var found = runs.get(id)
            .filter(h -> accountId != null && accountId.equals(h.accountId()));
        if (found.isEmpty()) return "没有这个 run（" + id.value() + "）—— 可能已被清理，或 runId 抄错。";
        var h = found.get();
        if (!h.terminal()) {
            return RunDescription.describe(h)
                + "\nrun 还没有结束，不能取完整结果；先用 get_task_status 查看进度。";
        }
        if (h.status() != RunStatus.SUCCEEDED) {
            return RunDescription.describe(h)
                + "\n只有成功结束的 run 才有完整正文；取消/失败/中断的结果不应被当作结论。";
        }

        String note = "";
        String full = readFullResult(accountId, id);
        if (full == null || full.isBlank()) {
            full = h.summary() == null ? "" : h.summary();
            if (full.isBlank() && h.error() != null) full = h.error();
            note = "\n（未找到对象存储里的全文，以下为 run 摘要/错误；"
                + "旧 run 或全文写入失败时会出现这种情况）";
        }
        if (full.isBlank()) {
            return "run " + id.value() + "（" + h.status() + "）没有可读取的结果正文。"
                + "\n" + (h.error() == null ? "" : h.error());
        }

        int total = full.length();
        int start = Math.max(0, Math.min(offset, total));
        int size = Math.max(1, Math.min(maxChars, MAX_RESULT_PAGE_CHARS));
        int end = Math.min(total, start + size);
        var sb = new StringBuilder();
        sb.append("runId: ").append(id.value()).append('\n')
          .append("标题: ").append(h.title()).append('\n')
          .append("状态: ").append(h.status()).append('\n')
          .append("全文: ").append(total).append(" 字符；本次返回 [")
          .append(start).append(", ").append(end).append(")\n");
        if (start >= total) {
            sb.append("offset 已到全文末尾（total=").append(total).append("）。\n");
            return sb.toString();
        }
        if (!note.isBlank()) sb.append(note).append('\n');
        sb.append("---\n").append(full, start, end);
        if (end < total) {
            sb.append("\n\n---\nnextOffset: ").append(end)
              .append("（按 get_task_result(runId, offset=").append(end)
              .append(", maxChars=").append(size).append(") 继续；不要一次取全文）");
        }
        return sb.toString();
    }

    /** 对象存储里的全文 key —— **账户分区**，runId 已在 {@link RunId} 收窄字符集。 */
    public static String resultKey(String accountId, RunId id) {
        return accountSegment(accountId) + "/" + id.value() + ".md";
    }

    /** 旧版无账户前缀 key；只用于读取历史对象，新写入不再使用。 */
    static String legacyResultKey(RunId id) {
        return id.value() + ".md";
    }

    /** 账户分区段（对象 key 的第一段）—— 同包的重放结果存储复用同一口径。 */
    static String accountSegment(String accountId) {
        String value = accountId == null || accountId.isBlank() ? "_unknown" : accountId;
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private void storeFullResult(String accountId, RunId id, String full) {
        if (objects == null || full == null || full.isBlank()) return;
        try {
            objects.put(RESULT_BUCKET, resultKey(accountId, id),
                full.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "text/markdown; charset=utf-8");
        } catch (Exception e) {
            // 全文写失败不把已经成功的诊断改成失败；get_task_result 会明确回退到摘要。
            LOG.warn("[run] 完整结果写入对象存储失败 {}：{}", id, e.getMessage());
        }
    }

    private void deleteFullResult(String accountId, RunId id) {
        if (objects == null) return;
        try {
            objects.delete(RESULT_BUCKET, resultKey(accountId, id));
        } catch (Exception e) {
            LOG.debug("[run] 清理未采用的结果对象失败 {}：{}", id, e.getMessage());
        }
    }

    private String readFullResult(String accountId, RunId id) {
        if (objects == null) return null;
        try {
            var current = objects.get(RESULT_BUCKET, resultKey(accountId, id));
            if (current.isPresent()) {
                return new String(current.get(), java.nio.charset.StandardCharsets.UTF_8);
            }
            // 兼容旧 key；调用方已先校验 run 归属，不会读别人的对象。
            return objects.get(RESULT_BUCKET, legacyResultKey(id))
                .map(bytes -> new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                .orElse(null);
        } catch (Exception e) {
            LOG.warn("[run] 读取完整结果失败 {}：{}", id, e.getMessage());
            return null;
        }
    }

    /**
     * 只在 run 还"活着"时落终态。
     *
     * <p>取消之后执行体仍会跑完（本期不做真中断），这一层负责**丢弃它的结果**：
     * 读到已终态就什么都不写。读与写之间的极小竞态由 {@code finish} 的迁移校验兜住
     * （它会抛 IllegalStateException），这里吞掉并记一行 —— 结果作废是预期行为，不是故障。
     */
    private boolean finishIfActive(RunId id, RunStatus status, String summary, String error) {
        return finishIfActive(id, status, summary, error, null);
    }

    private boolean finishIfActive(RunId id, RunStatus status, String summary, String error,
                                   RunLease lease) {
        if (runs.get(id).map(RunHandle::terminal).orElse(true)) {
            LOG.info("[run] {} 已是终态，丢弃本次执行结果（取消/中断生效）", id);
            return false;
        }
        try {
            if (lease != null) {
                if (!runs.finishGuarded(id, status, summary, error, lease)) {
                    LOG.info("[run] {} 落终态被租约/状态条件拒绝（失租或已终态），丢弃本次结果", id);
                    return false;
                }
                return true;
            }
            runs.finish(id, status, summary, error);
            return true;
        } catch (IllegalStateException e) {
            LOG.info("[run] {} 落终态时状态已变化，丢弃结果：{}", id, e.getMessage());
            return false;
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
