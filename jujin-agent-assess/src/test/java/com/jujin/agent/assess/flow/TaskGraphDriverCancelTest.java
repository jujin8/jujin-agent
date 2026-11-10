package com.jujin.agent.assess.flow;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.runtime.run.RunCancellations;
import com.jujin.agent.runtime.run.RunId;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.FlowEngine;
import com.jujin.freeway.flow.GraphSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **取消要真的停手**，不只是把结果作废。
 *
 * <p>改之前：`run_cancel` 把状态改成 CANCELLED，但 DAG 会一路跑完 —— 一次 full 深挖 27 次
 * LLM 调用，用户点了停止之后照付钱。现在图引擎在**每个节点边界**问一次
 * {@link RunCancellations#isCancelled}，命中就 {@code ctx.stop()}。
 *
 * <p>这条测试用一个三条节点的直线图验证：第一个节点里发起取消，后两个节点必须
 * **一个都不执行**。粒度如实说 —— 已经发出的那次调用会跑完，所以期望是"停在第 2 个之前"，
 * 不是"停在第 1 个中途"。
 */
class TaskGraphDriverCancelTest {

    private static final String GRAPH = """
        {
          "id": "cancel-probe", "title": "取消探针", "version": 3,
          "entry": "start",
          "nodes": [
            {"id": "start", "type": "start"},
            {"id": "a", "type": "activity", "task": "@a"},
            {"id": "b", "type": "activity", "task": "@b"},
            {"id": "c", "type": "activity", "task": "@c"},
            {"id": "end", "type": "end"}
          ],
          "links": [
            {"from": "start", "to": "a"},
            {"from": "a", "to": "b"},
            {"from": "b", "to": "c"},
            {"from": "c", "to": "end"}
          ]
        }
        """;

    @Test
    void cancelStopsTheNextNodesFromRunning() {
        var installed = new RunCancellations();
        var runId = RunId.of("r-cancel-probe");
        installed.arm(runId);

        var executed = new CopyOnWriteArrayList<String>();
        var driver = new TaskGraphDriver(Executors.newVirtualThreadPerTaskExecutor(), installed);
        driver.register("a", (ctx, node) -> {
            executed.add("a");
            installed.cancel(runId);      // 第一个节点执行中途发起取消
        });
        driver.register("b", (ctx, node) -> executed.add("b"));
        driver.register("c", (ctx, node) -> executed.add("c"));

        var ctx = FlowContext.of();
        ctx.put(KEY.RUN_ID, runId.value());
        FlowEngine.create(Map.of("default", driver)).eval(GraphSpec.fromText(GRAPH).create(), ctx);

        assertEquals(List.of("a"), executed, "取消之后 b/c 一个都不许跑（省的是真金白银的 LLM 调用）");
        assertTrue(ctx.isStopped(), "ctx 必须被标记停止，否则引擎会继续调度后续节点");
    }

    /** 反证：没有取消信号时，整条链必须跑完 —— 否则上面那条断言可能只是"图本来就没走完"。 */
    @Test
    void withoutCancelEveryNodeRuns() {
        var installed = new RunCancellations();
        var runId = RunId.of("r-no-cancel");
        installed.arm(runId);

        var executed = new CopyOnWriteArrayList<String>();
        var driver = new TaskGraphDriver(Executors.newVirtualThreadPerTaskExecutor(), installed);
        driver.register("a", (ctx, node) -> executed.add("a"));
        driver.register("b", (ctx, node) -> executed.add("b"));
        driver.register("c", (ctx, node) -> executed.add("c"));

        var ctx = FlowContext.of();
        ctx.put(KEY.RUN_ID, runId.value());
        FlowEngine.create(Map.of("default", driver)).eval(GraphSpec.fromText(GRAPH).create(), ctx);

        assertEquals(List.of("a", "b", "c"), executed);
        assertFalse(ctx.isStopped());
    }

    /** 没有 runId 的路径（同步诊断/回测重放）不该被取消信号影响。 */
    @Test
    void runsWithoutRunIdAreUnaffected() {
        var installed = new RunCancellations();
        installed.cancel(RunId.of("r-someone-else"));

        var executed = new CopyOnWriteArrayList<String>();
        var driver = new TaskGraphDriver(Executors.newVirtualThreadPerTaskExecutor(), installed);
        driver.register("a", (ctx, node) -> executed.add("a"));
        driver.register("b", (ctx, node) -> executed.add("b"));
        driver.register("c", (ctx, node) -> executed.add("c"));

        var ctx = FlowContext.of();     // 不写 RUN_ID
        FlowEngine.create(Map.of("default", driver)).eval(GraphSpec.fromText(GRAPH).create(), ctx);
        assertEquals(List.of("a", "b", "c"), executed);
    }
}
