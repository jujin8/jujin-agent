package com.jujin.agent.effects;

import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.ToolGate;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApprovalDenyToolTest {
    @Test
    void denyByNameWinsOverReadAllow() {
        var policy = ApprovalPolicy.unattended(java.util.Set.of())
            .denyTool("ask_user").denyTool("deep_diagnosis");
        assertEquals(ToolGate.Decision.DENY,
            policy.decide(new ToolSpec("ask_user", "", null, Sensitivity.READ, null)));
        assertEquals(ToolGate.Decision.DENY,
            policy.decide(new ToolSpec("deep_diagnosis", "", null, Sensitivity.READ, null)));
        assertEquals(ToolGate.Decision.ALLOW,
            policy.decide(new ToolSpec("get_quote", "", null, Sensitivity.READ, null)));
        assertEquals(ToolGate.Decision.DENY,
            policy.decide(new ToolSpec("save_report", "", null, Sensitivity.WRITE, null)));
    }
}
