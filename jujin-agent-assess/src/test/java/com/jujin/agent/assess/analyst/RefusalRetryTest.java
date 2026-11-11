package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.llm.LlmRefusalException;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 被模型端拒答时的行为：**最多重试一次，然后把原因说清**。
 *
 * <p>端到端实跑（2026-11-11）里政策分析师被拒，旧实现把它当"解析失败"，原因彻底看不见。
 * 而拒答**不是确定性的** —— 同一段提示词在另一时刻直接调用又正常返回（实测），
 * 所以策略是：先给一次重试（总量仍受 {@code maxAttempts} 约束），两次都拒才认定缺失。
 */
class RefusalRetryTest {

    /** 只做一件事：每次调用都抛拒答，并计数。 */
    private static final class RefusingAnalyst extends AnalystBase {
        private final AtomicInteger calls = new AtomicInteger();

        RefusingAnalyst() { super(new LlmClient() {
            @Override public JsonObject chatStructured(String systemPrompt, String userMessage) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
            @Override public JsonObject chatTurn(java.util.List<java.util.Map<String, Object>> messages,
                                                 java.util.List<Tool> tools) {
                return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
            }
        }, null); }

        @Override public String role() { return "probe"; }
        @Override public String label() { return "探针"; }
        @Override protected int maxAttempts() { return 2; }
        @Override protected String buildContext(FlowContext ctx, String code, String name, Market market) {
            return "";
        }
        @Override protected JsonObject callLlm(String context, String name, Market market) {
            calls.incrementAndGet();
            throw new LlmRefusalException("The request was rejected because it was considered high risk");
        }
        @Override protected String failMessage() { return "探针不可用"; }
    }

    @Test
    void refusalIsNotRetriedAndSaysWhy() {
        var analyst = new RefusingAnalyst();
        var ctx = FlowContext.of();
        ctx.put(KEY.CODE, "REFUSAL-PROBE-0001");     // 唯一标的，避开真实缓存命中
        ctx.put(KEY.MARKET, Market.CN);
        ctx.put(KEY.ACCOUNT_ID, "local");

        analyst.analyze(ctx);

        assertEquals(2, analyst.calls.get(),
            "maxAttempts=2 → 拒答允许一次重试；两次都被拒就停手（不再无限重打）");
        String err = ctx.getAs(KEY.error("probe"));
        assertNotNull(err);
        assertTrue(err.contains("拒答"), "错误串要能分辨拒答与解析失败：" + err);
        assertTrue(err.contains("high risk"), "供应商原话要保留：" + err);
        // 降级文本照旧写进节点输出（OUTPUT_CTX 在 analyze 结束时就清了，所以查 ctx 而不是查实例）
        assertEquals("探针不可用", com.jujin.agent.assess.core.NodeOutput.output(ctx, "probe"),
            "降级文本照旧，但原因已经写在 error 里");
    }
}
