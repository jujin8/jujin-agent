package com.jujin.agent.assess;

import com.jujin.agent.assess.core.InvestStyle;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link InvestStyle#of(String)} 的 canonical id 解析与回退。
 *
 * <p>诊断引擎以此值选择分析模版与仓位上限，解析必须严格正确。
 * 历史别名已退场；未知 id 仍按既有契约回退 VALUE，由 API 层负责拒绝拼写错误。
 */
class InvestStyleTest {

    @Test
    void of_byCanonicalId() {
        assertEquals("momentum", InvestStyle.of("momentum").id());
        assertEquals("value", InvestStyle.of("value").id());
        assertEquals("garp", InvestStyle.of("garp").id());
        assertEquals("quant", InvestStyle.of("quant").id());
    }

    @Test
    void of_canonicalIdsAreCaseInsensitive() {
        assertEquals("momentum", InvestStyle.of("MOMENTUM").id());
        assertEquals("value", InvestStyle.of("Value").id());
        assertEquals("garp", InvestStyle.of("Garp").id());
        assertEquals("quant", InvestStyle.of("QUANT").id());
        assertTrue(InvestStyle.isCanonical("MOMENTUM"));
        assertFalse(InvestStyle.isCanonical("trend"), "历史别名不是 canonical");
        assertFalse(InvestStyle.isCanonical("nonexistent"));
    }

    @Test
    void of_historicalAliasesAreNotMapped() {
        for (String alias : List.of("trend", "growth", "valuecontrarian", "mom", "quantitative")) {
            assertEquals("value", InvestStyle.of(alias).id(), "旧别名不得复活: " + alias);
        }
    }

    @Test
    void of_nullAndBlankFallbackToValue() {
        assertEquals("value", InvestStyle.of(null).id());
        assertEquals("value", InvestStyle.of("").id());
        assertEquals("value", InvestStyle.of("  ").id());
    }

    @Test
    void of_unknownFallbackToValue() {
        assertEquals("value", InvestStyle.of("nonexistent").id());
    }

    @Test
    void factoryDefaults() {
        assertNotNull(InvestStyle.defaultStyle());
        assertEquals("value", InvestStyle.defaultStyle().id());
    }

    /** LlmClientFake 证明端口边界可测。 */
    @Test
    void llmClientFake_returnsFixedResponse() throws Exception {
        var fake = LlmClientFake.of("{\"decision\":\"BUY\",\"position\":\"80\"}");
        var result = fake.chatStructured("prompt", "msg");
        assertEquals("BUY", result.getString("decision"));
        assertEquals("80", result.getString("position"));
    }
}
