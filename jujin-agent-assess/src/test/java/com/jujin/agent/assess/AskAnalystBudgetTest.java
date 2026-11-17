package com.jujin.agent.assess;

import com.jujin.agent.assess.core.KEY;

import com.jujin.agent.assess.analyst.Analyst;
import com.jujin.agent.assess.manager.ResearchManager;
import com.jujin.agent.storage.Market;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * `ask_analyst` 的**预算闸与零污染**。
 *
 * <p>四条必须钉住的纪律：
 * <ol>
 *   <li>总次数 ≤ 3 —— 追问是额外 LLM 调用，没有闸就是无底洞</li>
 *   <li>同一分析师 ≤ 1 次 —— 否则变成"对一个人反复追问"的 A/B 循环</li>
 *   <li>超预算**不调 LLM** —— 只回一句话让模型收敛</li>
 *   <li>追问**不改管线快照** —— {@code KEY.summary(role)} 逐字节不变</li>
 * </ol>
 */
class AskAnalystBudgetTest {

    /** 计数型假分析师：记录 ask 被调用几次、返回固定答案。 */
    private static final class FakeAnalyst implements Analyst {
        final String role;
        final AtomicInteger asks = new AtomicInteger();
        final AtomicInteger analyses = new AtomicInteger();

        FakeAnalyst(String role) { this.role = role; }

        @Override public void analyze(FlowContext ctx) { analyses.incrementAndGet(); }
        @Override public String summary() { return role + "摘要"; }
        @Override public String role() { return role; }
        @Override public String label() { return role + "分析师"; }
        @Override public String ask(FlowContext ctx, String question) {
            asks.incrementAndGet();
            return role + "答：" + question;
        }
    }

    private static Object invokeAsk(ResearchManager mgr, FlowContext ctx, String role, String q)
            throws Exception {
        Method m = ResearchManager.class.getDeclaredMethod("askAnalyst",
            FlowContext.class, Map.class);
        m.setAccessible(true);
        return m.invoke(mgr, ctx, Map.of("role", role, "question", q));
    }

    private static ResearchManager manager(List<Analyst> analysts) {
        return new ResearchManager(null, null, null, null, null, analysts);
    }

    private static FlowContext ctxWithSnapshot() {
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.MARKET, Market.CN);
        ctx.put(KEY.summary("analyst_technical"), "原始快照-市场");
        ctx.put(KEY.summary("analyst_news"), "原始快照-新闻");
        return ctx;
    }

    /** 每人一次：同一分析师第二次直接被拒，且**不再调 LLM**。 */
    @Test
    void sameAnalystOnlyOnce() throws Exception {
        var market = new FakeAnalyst("analyst_technical");
        var mgr = manager(List.of(market));
        var ctx = ctxWithSnapshot();

        invokeAsk(mgr, ctx, "analyst_technical", "问题一");
        assertEquals(1, market.asks.get());

        String second = String.valueOf(invokeAsk(mgr, ctx, "analyst_technical", "问题二"));
        assertEquals(1, market.asks.get(), "第二次不得再调 LLM");
        assertTrue(second.contains("已追问过 1 次"), second);
    }

    /** 总预算 3 次：第 4 次被拒，且不再调 LLM。 */
    @Test
    void totalBudgetIsThree() throws Exception {
        var a = new FakeAnalyst("analyst_technical");
        var b = new FakeAnalyst("analyst_news");
        var c = new FakeAnalyst("analyst_policy");
        var d = new FakeAnalyst("analyst_lockup");
        var mgr = manager(List.of(a, b, c, d));
        var ctx = ctxWithSnapshot();

        invokeAsk(mgr, ctx, "analyst_technical", "q1");
        invokeAsk(mgr, ctx, "analyst_news", "q2");
        invokeAsk(mgr, ctx, "analyst_policy", "q3");
        int totalAfterThree = a.asks.get() + b.asks.get() + c.asks.get();

        String fourth = String.valueOf(invokeAsk(mgr, ctx, "analyst_lockup", "q4"));
        assertEquals(3, totalAfterThree);
        assertEquals(0, d.asks.get(), "第 4 次不得调 LLM");
        assertTrue(fourth.contains("追问预算已用尽"), fourth);
    }

    /** 未知分析师：立刻报错并给可用名单，不调任何 LLM。 */
    @Test
    void unknownRoleIsRejected() throws Exception {
        var a = new FakeAnalyst("analyst_technical");
        var mgr = manager(List.of(a));
        var ctx = ctxWithSnapshot();

        String out = String.valueOf(invokeAsk(mgr, ctx, "analyst_nope", "q"));
        assertEquals(0, a.asks.get());
        assertTrue(out.contains("未知分析师"), out);
        assertTrue(out.contains("analyst_technical"), "要列出可用分析师: " + out);
    }

    /** 缺 question → 拒绝，不消耗预算。 */
    @Test
    void blankQuestionRejected() throws Exception {
        var a = new FakeAnalyst("analyst_technical");
        var mgr = manager(List.of(a));
        var ctx = ctxWithSnapshot();

        Method m = ResearchManager.class.getDeclaredMethod("askAnalyst",
            FlowContext.class, Map.class);
        m.setAccessible(true);
        String out = String.valueOf(m.invoke(mgr, ctx, Map.of("role", "analyst_technical")));
        assertEquals(0, a.asks.get());
        assertTrue(out.contains("缺 question"), out);
    }

    /**
     * **零污染**：追问前后管线快照逐字节不变 —— 这是选"不进 ctx"方案的全部理由。
     */
    @Test
    void pipelineSnapshotUntouched() throws Exception {
        var a = new FakeAnalyst("analyst_technical");
        var mgr = manager(List.of(a));
        var ctx = ctxWithSnapshot();
        String beforeMarket = ctx.getAs(KEY.summary("analyst_technical"));
        String beforeNews = ctx.getAs(KEY.summary("analyst_news"));

        invokeAsk(mgr, ctx, "analyst_technical", "会不会改折旧假设");

        assertEquals(beforeMarket, ctx.getAs(KEY.summary("analyst_technical")),
            "追问不得改写分析师产出（否则历史/缓存指纹/回放全失真）");
        assertEquals(beforeNews, ctx.getAs(KEY.summary("analyst_news")));
        // 也不得写错误锚点
        assertNull(ctx.getAs(KEY.error("analyst_technical")), "追问失败不该污染管线错误锚点");
    }

    /** 分析师的 analyze 不会被追问触发（追问走独立入口）。 */
    @Test
    void askDoesNotReenterAnalyze() throws Exception {
        var a = new FakeAnalyst("analyst_technical");
        var mgr = manager(List.of(a));
        invokeAsk(mgr, ctxWithSnapshot(), "analyst_technical", "q");
        assertEquals(0, a.analyses.get(), "追问不得重跑 analyze（那会重写管线键）");
    }
}
