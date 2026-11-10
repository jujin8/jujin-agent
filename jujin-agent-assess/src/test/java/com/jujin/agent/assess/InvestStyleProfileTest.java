package com.jujin.agent.assess;

import com.jujin.agent.assess.core.InvestStyle;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link InvestStyle#of(String)} 别名解析与回退。
 *
 * <p>诊断引擎以此值选择分析模版与仓位上限,解析必须严格正确。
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
    void of_aliasTrendToMomentum() {
        assertEquals("momentum", InvestStyle.of("trend").id());
    }

    @Test
    void of_aliasGrowthToGarp() {
        assertEquals("garp", InvestStyle.of("growth").id());
        assertEquals("garp", InvestStyle.of("garp").id());
    }

    @Test
    void of_aliasValueContrarian() {
        assertEquals("value", InvestStyle.of("valuecontrarian").id());
    }

    @Test
    void of_aliasQuantitative() {
        assertEquals("quant", InvestStyle.of("quantitative").id());
    }

    @Test
    void of_caseInsensitive() {
        assertEquals("momentum", InvestStyle.of("MOMENTUM").id());
        assertEquals("value", InvestStyle.of("VALUE").id());
        assertEquals("garp", InvestStyle.of("Garp").id());
        assertEquals("momentum", InvestStyle.of("Trend").id());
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
