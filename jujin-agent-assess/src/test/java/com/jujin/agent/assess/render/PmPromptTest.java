package com.jujin.agent.assess.render;

import com.jujin.agent.assess.contract.PmInput;
import com.jujin.agent.assess.core.InvestStyle;
import com.jujin.agent.assess.core.KEY;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PmPromptTest {

    @Test
    void contextIsAssembledFromOrderedSections() {
        FlowContext ctx = FlowContext.of()
            .put(KEY.INVEST_STYLE_ID, "value")
            .put(KEY.VOLATILITY_METRICS, "vol")
            .put(KEY.THESIS, "thesis");

        var result = PmPrompt.build(ctx, new PmInput(ctx), null, 0, 0, false,
            InvestStyle.of("value"));

        assertTrue(result.text().startsWith("=== 风险量化指标 ==="), result.text());
        assertTrue(result.text().contains("=== 投资论点 ===\nthesis"), result.text());
        assertTrue(result.sections().containsKey("风险量化指标"));
        assertTrue(result.sections().containsKey("投资论点"));
    }
}
