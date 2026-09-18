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
 * v3 task resolution — the DAG references handlers as {@code @name} and this
 * table is their only registry.
 *
 * <p>Freeway 1.5.3 removed the engine's marker registry: the graph vocabulary
 * is closed (inline component / {@code @name} / {@code #graphId}), and where
 * {@code @name} resolves to is the driver's business. The handler set here is
 * application composition — debate/risk rounds vary with config and are
 * assembled by {@link GraphSetup#ensureReady()} — while the framework engine
 * itself stays immutable after load.</p>
 */
public final class TaskGraphDriver implements FlowDriver {

    private final Map<String, TaskComponent> handlers = new ConcurrentHashMap<>();
    private final ExecutorService executor;

    public TaskGraphDriver(ExecutorService executor) {
        this.executor = executor;
    }

    /** Binds a name; re-binding is a wiring bug, not an overwrite. */
    public void register(String name, TaskComponent handler) {
        if (handlers.putIfAbsent(name, handler) != null) {
            throw new IllegalStateException(
                "task handler already registered: '" + name
                    + "' — each @name must have exactly one owner");
        }
    }

    /** The registered names — graph cross-validation and {@code PipelineContract} input. */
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
        return ExprEvaluator.evalCondition(condition.description(),
            exchanger.context().data());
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
