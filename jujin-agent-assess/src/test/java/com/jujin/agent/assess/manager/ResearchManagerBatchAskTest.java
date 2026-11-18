package com.jujin.agent.assess.manager;

import com.jujin.agent.assess.analyst.Analyst;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** manager 的批量追问：一次扣预算、并行执行、整批拒绝。 */
class ResearchManagerBatchAskTest {

    private static final class FakeAnalyst implements Analyst {
        private final String role;
        private final CountDownLatch barrier;
        final AtomicInteger calls = new AtomicInteger();

        FakeAnalyst(String role, CountDownLatch barrier) {
            this.role = role;
            this.barrier = barrier;
        }

        @Override public String role() { return role; }
        @Override public String summary() { return ""; }
        @Override public void analyze(FlowContext ctx) { }
        @Override public String ask(FlowContext ctx, String question) {
            calls.incrementAndGet();
            barrier.countDown();
            try {
                return barrier.await(1, TimeUnit.SECONDS) ? "together" : "alone";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        }
    }

    private static FlowContext ctx() {
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.MARKET, Market.CN);
        return ctx;
    }

    private static com.jujin.agent.runtime.tool.Tool tool(ResearchManager manager, FlowContext ctx) {
        return manager.toolsFor(ctx, "600519", Market.CN, null).get("ask_analysts");
    }

    @Test
    void batchRunsAnalystsConcurrently() throws Exception {
        var barrier = new CountDownLatch(2);
        var technical = new FakeAnalyst("analyst_technical", barrier);
        var policy = new FakeAnalyst("analyst_policy", barrier);
        var manager = new ResearchManager(null, null, null, null, null,
            List.of(technical, policy));
        var ctx = ctx();

        var result = tool(manager, ctx).invoke(Map.of("questions", List.of(
            Map.of("role", "analyst_technical", "question", "q1"),
            Map.of("role", "analyst_policy", "question", "q2"))));

        assertTrue(result.text().contains("[analyst_technical] together"), result.text());
        assertTrue(result.text().contains("[analyst_policy] together"), result.text());
        assertEquals(1, technical.calls.get());
        assertEquals(1, policy.calls.get());
    }

    @Test
    void batchOverBudgetIsRejectedBeforeAnyCall() throws Exception {
        var barrier = new CountDownLatch(4);
        var a = new FakeAnalyst("analyst_technical", barrier);
        var b = new FakeAnalyst("analyst_policy", barrier);
        var c = new FakeAnalyst("analyst_news", barrier);
        var d = new FakeAnalyst("analyst_fundamentals", barrier);
        var manager = new ResearchManager(null, null, null, null, null, List.of(a, b, c, d));
        var ctx = ctx();

        var result = tool(manager, ctx).invoke(Map.of("questions", List.of(
            Map.of("role", "analyst_technical", "question", "q1"),
            Map.of("role", "analyst_policy", "question", "q2"),
            Map.of("role", "analyst_news", "question", "q3"),
            Map.of("role", "analyst_fundamentals", "question", "q4"))));

        assertTrue(result.text().contains("追问预算不足"), result.text());
        assertEquals(0, a.calls.get() + b.calls.get() + c.calls.get() + d.calls.get(),
            "超预算必须整批拒绝，不能半批执行");
    }
}
