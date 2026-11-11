package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分析师**卡住**时的行为：预算到点就按缺失处理，管线继续。
 *
 * <p>依据是 2026-11-11 的真模型实跑：旧实例上「基本面 analyst starting」之后再没有 done，
 * 同批另外六个分析师早在 20 秒内完成，整条诊断却停在那里 —— 前端进度条不动、HTTP 请求
 * 没有回音。基本面是 {@code maxAttempts=3} 的那个，最坏情况 3 次 × 客户端内部 3 次阶梯
 * × 150s ≈ 22 分钟。
 *
 * <p>这条测试把预算缩到 1 秒，钉住三件事：**有限时间内返回**、**按失败记录**、
 * **原因说得出是超时**（不是"解析失败"）。
 */
class AnalystBudgetTest {

    /** 调用一开始就挂住，直到被取消打断。 */
    private static final class HangingAnalyst extends AnalystBase {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch interrupted = new CountDownLatch(1);

        HangingAnalyst() {
            super(new LlmClient() {
                @Override public JsonObject chatStructured(String s, String u) {
                    return JsonUtils.parseObject("{}");
                }
                @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                    return JsonUtils.parseObject("{}");
                }
            }, null);
        }

        @Override public String role() { return "probe"; }
        @Override public String label() { return "探针"; }
        @Override protected int budgetSeconds() { return 1; }
        @Override protected String buildContext(FlowContext ctx, String code, String name, Market m) {
            return "";
        }
        @Override protected JsonObject callLlm(String context, String name, Market market) throws Exception {
            entered.countDown();
            try {
                Thread.sleep(60_000);                 // 模拟"连接挂住，一直不返回"
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw e;
            }
            return JsonUtils.parseObject("{}");
        }
        @Override protected String failMessage() { return "探针不可用"; }
    }

    @Test
    void aHungCallIsAbandonedAtTheBudgetInsteadOfStallingThePipeline() {
        var analyst = new HangingAnalyst();
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "BUDGET-PROBE-0001");       // 唯一标的，避开真实缓存命中
        ctx.put(KEY.MARKET, Market.CN);
        ctx.put(KEY.ACCOUNT_ID, "local");

        // 预算 1 秒：给足调度余量，但绝不允许"永远不返回"
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> analyst.analyze(ctx),
            "分析师挂住时必须在上限内返回 —— 否则整次诊断没有任何后续事件");

        assertEquals("探针不可用", NodeOutput.output(ctx, "probe"), "按缺失处理，写降级文案");
        assertEquals(0, NodeOutput.confidence(ctx, "probe"), "缺失的维度不能冒充高置信");

        String err = ctx.getAs(KEY.error("probe"));
        assertNotNull(err, "要留 error 锚点 —— SSE 靠它把这一维标成失败");
        assertTrue(err.contains("超时"), "原因必须是超时，不能退化成“解析失败”：" + err);
        assertFalse(ctx.isStopped(), "一个维度缺失不该停住整张图");
    }

    @Test
    void cancellingTheBudgetActuallyInterruptsTheWorker() throws Exception {
        var analyst = new HangingAnalyst();
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "BUDGET-PROBE-0002");
        ctx.put(KEY.MARKET, Market.CN);
        ctx.put(KEY.ACCOUNT_ID, "local");

        analyst.analyze(ctx);

        assertTrue(analyst.entered.await(1, TimeUnit.SECONDS), "调用确实发出去了");
        assertTrue(analyst.interrupted.await(5, TimeUnit.SECONDS),
            "超时后要打断工作线程 —— 否则底层 HTTP 连接会一直占着全局并发槽位");
    }
}
