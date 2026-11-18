package com.jujin.agent.effects;

import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.session.SessionKey;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话级授权 —— 用户说过"可以"之后，**同一会话内**不再问。
 *
 * <p>两件事必须成立：授权只作用于本会话（跨会话不许生效），且它只放宽"询问"。
 */
class ApprovalGrantsTest {

    private static final SessionKey S1 = SessionKey.of("local", "s1");
    private static final SessionKey S2 = SessionKey.of("local", "s2");
    private static final SessionKey OTHER = SessionKey.of("family", "s1");

    private static Tool writeTool() {
        return new Tool() {
            @Override public String name() { return "save_report"; }
            @Override public String description() { return "d"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) { return "ok"; }
        };
    }

    @Test
    void grantMakesAllowedInThatSession() {
        var grants = new ApprovalGrants();
        var policy = ApprovalPolicy.withGrants(ApprovalPolicy.confirmWrites(),
            name -> grants.isGranted(S1, name));

        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK, policy.decide(writeTool().spec()));

        grants.grant(S1, "save_report");
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ALLOW, policy.decide(writeTool().spec()));
    }

    /** **作用域必须是会话** —— 换个会话又要问。 */
    @Test
    void grantDoesNotLeakToOtherSessions() {
        var grants = new ApprovalGrants();
        grants.grant(S1, "save_report");

        assertTrue(grants.isGranted(S1, "save_report"));
        assertFalse(grants.isGranted(S2, "save_report"), "授权不得跨会话");
        assertFalse(grants.isGranted(OTHER, "save_report"), "授权不得跨账户");

        var policyS2 = ApprovalPolicy.withGrants(ApprovalPolicy.confirmWrites(),
            name -> grants.isGranted(S2, name));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.ASK, policyS2.decide(writeTool().spec()));
    }

    @Test
    void revokeRestoresAsking() {
        var grants = new ApprovalGrants();
        grants.grant(S1, "save_report");
        grants.revoke(S1, "save_report");
        assertFalse(grants.isGranted(S1, "save_report"));
        assertTrue(grants.granted(S1).isEmpty());
    }

    @Test
    void grantListIsSortedForDisplay() {
        var grants = new ApprovalGrants();
        grants.grant(S1, "save_report");
        grants.grant(S1, "add_to_watchlist");
        assertEquals(java.util.List.of("add_to_watchlist", "save_report"), grants.granted(S1));
    }

    @Test
    void nullToolSpecIsStillDenied() {
        var grants = new ApprovalGrants();
        var policy = ApprovalPolicy.withGrants(ApprovalPolicy.confirmWrites(),
            name -> grants.isGranted(S1, name));
        assertEquals(com.jujin.agent.runtime.tool.ToolGate.Decision.DENY, policy.decide((ToolSpec) null));
    }

    @Test
    void clearRemovesSession() {
        var grants = new ApprovalGrants();
        grants.grant(S1, "x");
        assertEquals(1, grants.sessionCount());
        grants.clear(S1);
        assertEquals(0, grants.sessionCount());
    }

    @Test
    void blankInputsAreIgnored() {
        var grants = new ApprovalGrants();
        grants.grant((SessionKey) null, "x");
        grants.grant(S1, "  ");
        assertTrue(grants.granted(S1).isEmpty());
    }

    @Test
    void grantExpiresAfterTtl() throws Exception {
        var grants = new ApprovalGrants(new InMemoryApprovalGrantStore(), 1);
        grants.grant(S1, "save_report");
        Thread.sleep(5);
        assertFalse(grants.isGranted(S1, "save_report"), "TTL 到期后必须重新询问");
        assertTrue(grants.granted(S1).isEmpty());
    }

}
