package com.jujin.agent.assess.llm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * "模型拒答"要能从"格式坏了"里分出来。
 *
 * <p>起因是端到端实跑（2026-11-11）：政策分析师每轮都收到
 * {@code The request was rejected because it was considered high risk}（HTTP 200），
 * 于是落进"内容不是 JSON"那条路径 —— 日志说"解析失败"、节点降级、还重试了一次。
 * 真实原因（供应商内容策略）在整条链路里看不见。
 */
class RefusalDetectionTest {

    @Test
    void providerRejectionIsRecognized() {
        assertTrue(LlmClientDefault.looksLikeRefusal(
            "The request was rejected because it was considered high risk"));
        assertTrue(LlmClientDefault.looksLikeRefusal(
            "I'm sorry, but I cannot assist with that request."));
        assertTrue(LlmClientDefault.looksLikeRefusal("抱歉，我无法协助这个请求。"));
    }

    /** 以 JSON 开头的一律不是拒答 —— 哪怕正文里恰好出现 "high risk" 这种词。 */
    @Test
    void jsonContentIsNeverARefusal() {
        assertFalse(LlmClientDefault.looksLikeRefusal(
            "{\"llm_summary\":\"政策构成 high risk 因素\",\"llm_sentiment\":\"neutral\"}"));
        assertFalse(LlmClientDefault.looksLikeRefusal("```json\n{\"a\":1}\n```"));
    }

    /** 收得紧：普通非 JSON 文本（格式坏了）不能被误判成拒答，否则真 bug 会被掩盖。 */
    @Test
    void ordinaryMalformedOutputIsNotARefusal() {
        assertFalse(LlmClientDefault.looksLikeRefusal("Sure! Here is the analysis you asked for:"));
        assertFalse(LlmClientDefault.looksLikeRefusal("分析如下：技术面偏弱"));
        assertFalse(LlmClientDefault.looksLikeRefusal(""));
        assertFalse(LlmClientDefault.looksLikeRefusal(null));
    }

    @Test
    void exceptionCarriesProviderWording() {
        var e = new LlmRefusalException("The request was rejected because it was considered high risk");
        assertTrue(e.getMessage().contains("拒答"));
        assertTrue(e.getMessage().contains("high risk"), "供应商原话必须保留（排障第一线索）");
    }
}
