package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** PM 输出规范化的唯一口径：clamp、BUY 零仓降级、非法数值兜底。 */
class PmDecisionNormalizerTest {

    private static JsonObject doc(String decision, String confidence, String position) {
        return JsonUtils.parseObject("{\"llm_pm_decision\":\"" + decision
            + "\",\"llm_pm_confidence\":\"" + confidence
            + "\",\"llm_pm_position\":\"" + position
            + "\",\"llm_pm_reasoning\":\"看多\",\"llm_pm_invalidation\":\"[]\"}");
    }

    @Test
    void clampsConfidenceAndPositionToStyleLimit() {
        var style = InvestStyle.of("value");
        var n = PmDecisionNormalizer.normalize(doc("BUY", "150", "999"), style, "test");

        assertEquals("BUY", n.decision());
        assertEquals(100, n.confidence());
        assertEquals(style.risk().maxPositionPct(), n.position());
        assertEquals(style.risk().maxPositionPct(), n.maxPositionPct());
    }

    @Test
    void buyWithZeroPositionDowngradesToHold() {
        var n = PmDecisionNormalizer.normalize(doc("BUY", "80", "0"),
            InvestStyle.of("value"), "test");

        assertEquals("HOLD", n.decision());
        assertTrue(n.reason().startsWith("[一致性降级："));
    }

    @Test
    void unparsableNumbersFallBackToFiftyZero() {
        var n = PmDecisionNormalizer.normalize(doc("HOLD", "abc", "abc"),
            InvestStyle.of("value"), "test");

        assertEquals(50, n.confidence());
        assertEquals(0, n.position());
    }
}
