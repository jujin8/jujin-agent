package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 账户覆盖模型/网关后，诊断指纹必须变；没有覆盖时必须与旧基线逐字节一致。
 */
class DiagnosisFreshnessAccountTest {

    private static DiagnosisFreshness freshness(LlmModelKeySource source) {
        return new DiagnosisFreshness(null, null, null, null,
            "acct-fast-1", "acct-deep-1", "ignored-thinking", "https://gw.example/v1", source);
    }

    @Test
    void accountModelKeyChangesLogicHashOnlyForThatAccount() {
        var base = freshness(null);
        var withAccounts = freshness(accountId -> "alpha".equals(accountId)
            ? "acct-fast-2:acct-deep-2:acct-deep-2@https://acct.example/v1" : null);
        var style = InvestStyle.of("value");

        String globalHash = base.logicHash(style, "{}", 2, 1, "full", null);
        assertEquals(globalHash, base.logicHash(style, "{}", 2, 1, "full"),
            "旧签名必须等价于无账户");
        assertEquals(globalHash, withAccounts.logicHash(style, "{}", 2, 1, "full", "beta"),
            "没有覆盖的账户沿用全局键");
        assertNotEquals(globalHash, withAccounts.logicHash(style, "{}", 2, 1, "full", "alpha"),
            "换模型/网关必须改变该账户的指纹");
    }
}
