package com.jujin.agent.assess.flow;

import com.jujin.agent.assess.core.LlmUsageTracker;

import com.jujin.freeway.flow.ConditionDesc;
import com.jujin.freeway.flow.ExprEvaluator;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowEvaluation;
import com.jujin.freeway.flow.TaskDesc;
import com.jujin.freeway.flow.TaskHandler;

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

    private final Map<String, TaskHandler> handlers = new ConcurrentHashMap<>();
    private final ExecutorService executor;

    public TaskGraphDriver(ExecutorService executor) {
        this.executor = executor;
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
    public boolean handleCondition(FlowEvaluation evaluation, ConditionDesc condition)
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
    public void handleTask(FlowEvaluation evaluation, TaskDesc task) throws Throwable {
        if (task.isEmpty()) {
            return;
        }
        // 节点边界 = 用量归属边界：把节点 id 作为"角色"记到 LlmUsageTracker。
        // 这样"哪个节点烧了多少 token / 缓存命中多少 / 首 token 多慢"才有归属，
        // 否则只有全局总数，无法回答"该瘦身哪一步"。
        String role = task.node() == null ? null : task.node().id();
        LlmUsageTracker.enterRole(role);
        try {
            runTask(evaluation, task);
        } finally {
            LlmUsageTracker.exitRole();
        }
    }

    private void runTask(FlowEvaluation evaluation, TaskDesc task) throws Throwable {
        if (task.handler() != null) {
            task.handler().run(evaluation.context(), task.node());
            return;
        }
        String description = task.description();
        if (task.isGraphRef()) {
            evaluation.runGraph(
                evaluation.engine().graphOrThrow(description.substring(1)));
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
