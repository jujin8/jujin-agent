package com.jujin.agent.analyst;

import com.jujin.agent.analyst.contract.PmOutput;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.ExprEvaluator;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **早停**（T3）—— 数据不足时不硬凑结论。
 *
 * <p>它不是"优化延迟"：正常路径（`failCount ≤ 3`）**一个字节都不会变快**。
 * 它处理的是异常路径：7 个分析师里 6 个失败时，后续辩论/计划/交易
 * 全是在残缺输入上做出来的 —— 那不是谨慎的判断，是幻觉的放大器。
 *
 * <p>这里钉三件：
 * <ol>
 *   <li>DAG 的 `when` 表达式在阈值两侧的行为（边界 5/6）</li>
 *   <li>阈值常量与表达式同值（防止改一处忘另一处）</li>
 *   <li>降级写入**不产生可统计的"建议"**，且带 DEGRADED 标记</li>
 * </ol>
 */
class EarlyStopTest {

    /** 与 DAG 里 degraded_gate 的 when 完全一致的表达式。 */
    private static final String SKIP_TO_PM = "quality_failure_count >= 6";
    private static final String KEEP_GOING = "quality_failure_count < 6";

    private static Map<String, Object> ctx(int failures) {
        var m = new HashMap<String, Object>();
        m.put(KEY.QUALITY_FAILURE_COUNT, failures);
        return m;
    }

    /** 边界：5 继续、6 早停。 */
    @Test
    void thresholdIsExactlySix() {
        assertTrue(ExprEvaluator.evalCondition(KEEP_GOING, ctx(0)));
        assertTrue(ExprEvaluator.evalCondition(KEEP_GOING, ctx(3)));
        assertTrue(ExprEvaluator.evalCondition(KEEP_GOING, ctx(5)));
        assertFalse(ExprEvaluator.evalCondition(KEEP_GOING, ctx(6)));
        assertFalse(ExprEvaluator.evalCondition(KEEP_GOING, ctx(7)));

        assertFalse(ExprEvaluator.evalCondition(SKIP_TO_PM, ctx(5)));
        assertTrue(ExprEvaluator.evalCondition(SKIP_TO_PM, ctx(6)));
        assertTrue(ExprEvaluator.evalCondition(SKIP_TO_PM, ctx(7)));
    }

    /** 缺 key（老图/单测场景）时按 0 处理 —— 不能因为没写就早停。 */
    @Test
    void missingKeyDoesNotTriggerEarlyStop() {
        assertTrue(ExprEvaluator.evalCondition(KEEP_GOING, new HashMap<>()));
        assertFalse(ExprEvaluator.evalCondition(SKIP_TO_PM, new HashMap<>()));
    }

    /** Java 常量与 DAG 表达式必须同值：改一处忘另一处会让两条路走出不同结果。 */
    @Test
    void javaThresholdMatchesGraphExpression() {
        assertEquals(6, PmDecider.DEGRADED_THRESHOLD);
        assertTrue(ExprEvaluator.evalCondition(SKIP_TO_PM,
            ctx(PmDecider.DEGRADED_THRESHOLD)), "阈值本身必须触发早停");
        assertFalse(ExprEvaluator.evalCondition(SKIP_TO_PM,
            ctx(PmDecider.DEGRADED_THRESHOLD - 1)), "阈值下一档必须继续");
    }

    /**
     * **拓扑断言**：早停必须是一条真实存在的 exclusive 分支。
     *
     * <p>为什么钉 JSON 而不只钉表达式：表达式对了但**没接进图**，等于没做 ——
     * 而这类"写了规则没接线"的残留，跑起来一切正常（只是永远走不到那条路）。
     *
     * <p>同时验证 XOR 性质：两个分支的 `when` 必须**恰好互补**，
     * 否则会出现"两条都命中"（重复执行）或"两条都不命中"（死路，引擎会抛 dead end）。
     */
    @Test
    void graphTopologyHasExclusiveEarlyStop() throws Exception {
        String json;
        try (var in = getClass().getResourceAsStream("/graphs/stock-diagnosis.json")) {
            assertNotNull(in, "图资源必须存在");
            json = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        var graph = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);

        // ① degraded_gate 是 exclusive
        var nodes = graph.getArray("nodes");
        boolean found = false;
        for (int i = 0; i < nodes.size(); i++) {
            var n = nodes.getObject(i);
            if ("degraded_gate".equals(n.getString("id"))) {
                found = true;
                assertEquals("exclusive", n.getString("type"), "必须是 exclusive（互斥分支）");
            }
        }
        assertTrue(found, "缺 degraded_gate 节点 —— 早停没接进图");

        // ② quality_gate 只能走向 degraded_gate（不能绕过它直连 manager）
        var links = graph.getArray("links");
        boolean directToManager = false;
        String keepGoing = null, skipToPm = null;
        boolean gateToGate = false;
        for (int i = 0; i < links.size(); i++) {
            var l = links.getObject(i);
            String from = l.getString("from"), to = l.getString("to"), when = l.getString("when");
            if ("quality_gate".equals(from) && "manager".equals(to)) directToManager = true;
            if ("quality_gate".equals(from) && "degraded_gate".equals(to)) gateToGate = true;
            if ("degraded_gate".equals(from) && "manager".equals(to)) keepGoing = when;
            if ("degraded_gate".equals(from) && "pm".equals(to)) skipToPm = when;
        }
        assertFalse(directToManager, "quality_gate 仍直连 manager —— 早停会被绕过");
        assertTrue(gateToGate, "quality_gate 必须先经过 degraded_gate");
        assertNotNull(keepGoing, "缺「数据可用」分支");
        assertNotNull(skipToPm, "缺「数据不足早停」分支");

        // ③ XOR：阈值两侧恰好一条命中
        for (int f : new int[]{0, 3, 5, 6, 7}) {
            var c = ctx(f);
            boolean a = ExprEvaluator.evalCondition(keepGoing, c);
            boolean b = ExprEvaluator.evalCondition(skipToPm, c);
            assertNotEquals(a, b, "failCount=" + f + " 时两条分支必须恰好命中一条（XOR）");
        }
    }

    /**
     * **降级时一次 LLM 都不调** —— 这是早停的全部意义所在。
     *
     * <p>如果这里还在调模型，那"早停"就只是"省了几个后续节点"，
     * 却仍然花一次贵模型把残缺输入炼成一个编出来的结论。
     */
    @Test
    void degradedPathNeverCallsTheLlm() {
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        com.jujin.agent.analyst.LlmClient countingClient = new com.jujin.agent.analyst.LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(
                    String system, String user) {
                calls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatWithTools(
                    String system, String user, java.util.List<Tool> tools,
                    ToolExecutor exec, int maxTurns) {
                calls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                    java.util.List<java.util.Map<String, Object>> messages,
                    java.util.List<Tool> tools) {
                calls.incrementAndGet();
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
        };

        var decider = new PmDecider(countingClient, null,
            InvestStyleProfile.of("value"), 1, 1, false);
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "600519");
        ctx.put(KEY.QUALITY_FAILURE_COUNT, 6);

        decider.accept(ctx, null);   // accept 不读 node 参数（节点身份由 KEY 决定）

        assertEquals(0, calls.get(), "降级路径必须零 LLM 调用");
        assertEquals("HOLD", ctx.getAs(KEY.PM_DECISION));
        assertEquals("0", ctx.getAs(KEY.PM_CONFIDENCE), "没有判断就没有置信度");
        assertEquals("true", String.valueOf((Object) ctx.getAs(KEY.DEGRADED)));
    }

    /** 降级写入：决策不可被当成"看空"，且带标记与原因。 */
    @Test
    void degradedOutputIsNotARecommendation() {
        var ctx = FlowContext.of();
        PmOutput.commitDegraded(ctx, "6/7 分析师失败");

        assertEquals("HOLD", ctx.getAs(KEY.PM_DECISION), "决策值只能是中性占位");
        assertEquals("0", ctx.getAs(KEY.PM_CONFIDENCE), "置信度必须为 0 —— 没有判断就没有置信度");
        assertEquals("0", ctx.getAs(KEY.PM_POSITION), "不得给出仓位");
        assertTrue(String.valueOf((Object) ctx.getAs(KEY.PM_REASONING)).contains("不构成决策建议"),
            String.valueOf((Object) ctx.getAs(KEY.PM_REASONING)));
        assertEquals("true", String.valueOf((Object) ctx.getAs(KEY.DEGRADED)),
            "必须带标记：否则复盘统计会把「没结论」当成「看空但没跌」");
        assertTrue(String.valueOf((Object) ctx.getAs(KEY.DEGRADED_REASON)).contains("分析师失败"),
            String.valueOf((Object) ctx.getAs(KEY.DEGRADED_REASON)));
    }
}
