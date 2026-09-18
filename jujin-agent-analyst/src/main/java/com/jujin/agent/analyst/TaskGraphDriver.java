package com.jujin.agent.analyst;

import com.jujin.freeway.flow.ConditionDesc;
import com.jujin.freeway.flow.ExprEvaluator;
import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.flow.FlowExchanger;
import com.jujin.freeway.flow.TaskComponent;
import com.jujin.freeway.flow.TaskDesc;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/**
 * v3 任务解析 — DAG 以 {@code @name} 引用 handler，本表是其唯一注册表。
 *
 * <p>Freeway 1.5.3 删除了引擎自带的 marker 表：任务词汇表封闭（内联组件 /
 * {@code @name} / {@code #graphId}），{@code @name} 解析到哪是 driver 的职责。
 * 表内容由应用组装——辩论/风险轮数随配置变化，由 {@link GraphSetup#ensureReady()}
 * 装配——框架引擎加载后保持不可变。虚线程 executor 供 PARALLEL 分支 fan-out。</p>
 */
public final class TaskGraphDriver implements FlowDriver {

    private final Map<String, TaskComponent> handlers = new ConcurrentHashMap<>();
    private final ExecutorService executor;

    public TaskGraphDriver(ExecutorService executor) {
        this.executor = executor;
    }

    /** 绑定名字；重名是接线错误，不做静默覆盖。 */
    public void register(String name, TaskComponent handler) {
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
    public boolean handleCondition(FlowExchanger exchanger, ConditionDesc condition)
            throws Throwable {
        if (condition.component() != null) {
            return condition.component().test(exchanger.context());
        }
        String description = condition.description();
        if (description != null && description.trim().startsWith("@")) {
            throw new IllegalStateException(
                "this driver keeps conditions as expressions; '@' component "
                    + "conditions are not registered here — rewrite as an "
                    + "expression or register the predicate as a task");
        }
        return ExprEvaluator.evalCondition(description, exchanger.context().data());
    }

    @Override
    public void handleTask(FlowExchanger exchanger, TaskDesc task) throws Throwable {
        if (task.isEmpty()) {
            return;
        }
        if (task.component() != null) {
            task.component().run(exchanger.context(), task.node());
            return;
        }
        String description = task.description();
        if (task.isGraphRef()) {
            exchanger.runGraph(
                exchanger.engine().graphOrThrow(description.substring(1)));
            return;
        }
        if (task.isComponentRef()) {
            String name = description.substring(1);
            TaskComponent handler = handlers.get(name);
            if (handler == null) {
                throw new IllegalStateException(
                    "no task handler registered for '@" + name + "' — "
                        + "GraphSetup.ensureReady() must assemble it before the first "
                        + "eval (a debate/risk round count disagreeing with the graph "
                        + "is the usual cause)");
            }
            handler.run(exchanger.context(), task.node());
            return;
        }
        throw new IllegalArgumentException(
            "Unsupported task description '" + description + "' on node '"
                + task.node().id() + "' — the vocabulary is @name (this table), "
                + "#graphId or an inline component");
    }
}
