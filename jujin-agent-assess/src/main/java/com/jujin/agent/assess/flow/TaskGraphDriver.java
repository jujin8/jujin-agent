package com.jujin.agent.assess.flow;

import com.jujin.agent.runtime.identity.LlmAccountContext;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.LlmUsageTracker;

import com.jujin.freeway.flow.ConditionDesc;
import com.jujin.freeway.flow.ExprEvaluator;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.FlowExecution;
import com.jujin.freeway.flow.TaskDesc;
import com.jujin.freeway.flow.TaskHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * v3 任务解析 — DAG 以 {@code @name} 引用 handler，本表是其唯一注册表。
 *
 * <p>引擎不再自带 marker 表：任务词汇表封闭（内联 handler /
 * {@code @name} / {@code #graphId}），{@code @name} 解析到哪是 driver 的职责。
 * 表内容由应用组装——辩论/风险轮数随配置变化，由 {@code PipelineAssembly#ensureReady()}
 * 装配——框架引擎加载后保持不可变。虚线程 executor 供 PARALLEL 分支 fan-out。</p>
 */
public final class TaskGraphDriver implements FlowDriver {

    private static final Logger LOG = LoggerFactory.getLogger(TaskGraphDriver.class);

    private final Map<String, TaskHandler> handlers = new ConcurrentHashMap<>();
    private final ExecutorService executor;
    /** 取消信号（可空：CLI/单测没有 run 这一层）。 */
    private final com.jujin.agent.runtime.run.RunCancellations cancellations;

    public TaskGraphDriver(ExecutorService executor) {
        this(executor, null);
    }

    public TaskGraphDriver(ExecutorService executor,
                           com.jujin.agent.runtime.run.RunCancellations cancellations) {
        this.executor = executor;
        this.cancellations = cancellations;
    }

    /** 绑定名字；重名是接线错误，不做静默覆盖。 */
    public void register(String name, TaskHandler handler) {
        if (handlers.putIfAbsent(name, handler) != null) {
            throw new IllegalStateException(
                "task handler already registered: '" + name
                    + "' — each @name must have exactly one owner");
        }
    }

    /** 已注册名字集合 — 图交叉校验与 {@code PipelineContract} 的单一真值源。 */
    public Set<String> registeredNames() {
        return Set.copyOf(handlers.keySet());
    }

    @Override
    public ExecutorService executor() {
        return executor;
    }

    @Override
    public boolean handleCondition(FlowExecution evaluation, ConditionDesc condition)
            throws Throwable {
        if (condition.handler() != null) {
            return condition.handler().test(evaluation.context());
        }
        String description = condition.description();
        if (description != null && description.trim().startsWith("@")) {
            throw new IllegalStateException(
                "this driver keeps conditions as expressions; '@' component "
                    + "conditions are not registered here — rewrite as an "
                    + "expression or register the predicate as a task");
        }
        return ExprEvaluator.evalCondition(description, evaluation.context().data());
    }

    @Override
    public void handleTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
        if (task.isEmpty()) {
            return;
        }
        // 节点边界 = 用量归属边界：把节点 id 作为"角色"记到 LlmUsageTracker。
        // 这样"哪个节点烧了多少 token / 缓存命中多少 / 首 token 多慢"才有归属，
        // 否则只有全局总数，无法回答"该瘦身哪一步"。
        if (cancelled(evaluation.context())) return;      // 取消：不再调度后续节点
        String role = task.node() == null ? null : task.node().id();
        String account = evaluation.context().getAs(KEY.ACCOUNT_ID);
        if (com.jujin.agent.assess.engine.DiagnosisEngine.REPLAY_ACCOUNT.equals(account)) {
            account = null;   // 回放不绑定账户 → 全局 key
        }
        LlmUsageTracker.enterRole(role);
        try (var llmScope = LlmAccountContext.open(account)) {
            runTask(evaluation, task);
        } finally {
            LlmUsageTracker.exitRole();
        }
    }

    /**
     * 这条 run 被要求停了吗 —— 是就 {@code ctx.stop()} 并返回 true。
     *
     * <p><b>粒度如实说</b>：检查在**节点边界**，已经发出的那次 LLM 调用会自然返回。
     * 所以取消的效果是"最多再跑完当前节点"，而不是"立刻掐断"。
     * 想更细就得穿透到 HTTP 客户端，那既不安全（请求已计费）也不确定（线程中断在
     * 各客户端的语义不同）。
     */
    private boolean cancelled(FlowContext ctx) {
        if (cancellations == null) return false;
        String runId = ctx.getAs(com.jujin.agent.assess.core.KEY.RUN_ID);
        if (!cancellations.isCancelled(runId)) return false;
        LOG.info("[flow] run {} 已取消，停止调度后续节点（当前节点结果作废）", runId);
        ctx.stop();
        return true;
    }

    private void runTask(FlowExecution evaluation, TaskDesc task) throws Throwable {
        if (task.handler() != null) {
            task.handler().run(evaluation.context(), task.node());
            return;
        }
        String description = task.description();
        if (task.isGraphRef()) {
            evaluation.runGraph(
                evaluation.engine().require(description.substring(1)));
            return;
        }
        if (task.isHandlerRef()) {
            String name = description.substring(1);
            TaskHandler handler = handlers.get(name);
            if (handler == null) {
                throw new IllegalStateException(
                    "no task handler registered for '@" + name + "' — "
                        + "the pipeline assembly must register it before the first "
                        + "eval (a debate/risk round count disagreeing with the graph "
                        + "is the usual cause)");
            }
            handler.run(evaluation.context(), task.node());
            return;
        }
        throw new IllegalArgumentException(
            "Unsupported task description '" + description + "' on node '"
                + task.node().id() + "' — the vocabulary is @name (this table), "
                + "#graphId or an inline component");
    }
}
