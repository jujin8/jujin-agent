package com.jujin.agent.assess.llm;

import com.jujin.agent.runtime.identity.LlmAccountContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Bearer 只在传输层产出；账户 key 必须在这里赢过全局 key，关闭后回落。
 *
 * <p>流式与非流式共用 {@link LlmHttpTransport#authorization()}，所以这一处正确，
 * 两条路径就都正确 —— 否则缺失的边界只会表现为"某些请求悄悄用了全局 key"。
 */
class LlmHttpTransportAccountTest {

    private static LlmHttpTransport transport(String globalKey, LlmCredentialSource source) {
        return new LlmHttpTransport(globalKey, "https://api.deepseek.com", null, "deepseek-chat",
            source);
    }

    @Test
    void accountKeyWinsOnlyInsideItsScope() {
        var t = transport("global-key",
            account -> account == null ? null : "account-" + account + "-key");

        assertEquals("Bearer global-key", t.authorization());

        try (var ignored = LlmAccountContext.open("alpha")) {
            assertEquals("Bearer account-alpha-key", t.authorization());
        }
        assertEquals("Bearer global-key", t.authorization(), "作用域关闭后必须回落全局");
    }

    @Test
    void nullAccountKeyFallsBackToGlobal() {
        var t = transport("global-key", account -> null);
        try (var ignored = LlmAccountContext.open("alpha")) {
            assertEquals("Bearer global-key", t.authorization());
        }
    }

    @Test
    void blankResolvedKeyFallsBackToGlobal() {
        var t = transport("global-key", account -> "   ");
        try (var ignored = LlmAccountContext.open("alpha")) {
            assertEquals("Bearer global-key", t.authorization());
        }
    }

    @Test
    void noGlobalKeyButAccountKeyStillWorks() {
        var t = transport("", account -> "account-key-123456");
        try (var ignored = LlmAccountContext.open("alpha")) {
            assertEquals("Bearer account-key-123456", t.authorization());
        }
        assertEquals("", t.authorization(), "没有账户上下文且全局为空 → 无 Authorization");
    }

    @Test
    void missingEverythingProducesEmptyHeader() {
        var t = transport(null, null);
        assertEquals("", t.authorization());
    }
}
