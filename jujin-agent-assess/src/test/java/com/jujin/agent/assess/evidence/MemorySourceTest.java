package com.jujin.agent.assess.evidence;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.EvidenceQuery;
import com.jujin.agent.storage.evidence.EvidenceScope;
import com.jujin.agent.storage.evidence.EvidenceStatus;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 历史记忆 → 证据：**账户边界与"没有记忆"都要说清**。
 *
 * <p>记忆按账户隔离（S5 为此做过目录级迁移）：没有账户上下文时宁可回空并说明，
 * 也不能回落到某个默认账户 —— 那正是当年"串味"的形态。
 */
class MemorySourceTest {

    private static EvidenceScope scope(String account) {
        return new EvidenceScope(account, Market.CN, null, "test");
    }

    @Test
    void missingCodeIsSaid() {
        var src = new MemorySource((a, c, r) -> "x");
        assertTrue(src.retrieve(EvidenceQuery.structured(Map.of()), scope("local")).note().contains("code"));
    }

    @Test
    void missingAccountIsRefusedNotDefaulted() {
        var src = new MemorySource((a, c, r) -> "x");
        var r = src.retrieve(EvidenceQuery.structured(Map.of("code", "600519")), scope(null));
        assertEquals(EvidenceStatus.EMPTY, r.status());
        assertTrue(r.note().contains("账户"), r.note());
    }

    @Test
    void noMemorySaysSo() {
        var src = new MemorySource((a, c, r) -> "");
        var r = src.retrieve(EvidenceQuery.structured(Map.of("code", "600519")), scope("local"));
        assertEquals(EvidenceStatus.EMPTY, r.status());
        assertTrue(r.note().contains("没有"), r.note());
    }

    @Test
    void returnsMemoryAsEvidenceWithAccountScopedUri() {
        var src = new MemorySource((a, c, r) -> "上次判断：估值偏高，等回踩。");
        var r = src.retrieve(EvidenceQuery.structured(
            Map.of("code", "600519", "role", "manager")), scope("local"));

        assertEquals(EvidenceStatus.OK, r.status());
        assertEquals("memory:local:600519:manager", r.items().get(0).uri());
        assertTrue(r.items().get(0).text().contains("等回踩"));
    }

    @Test
    void lookupFailureIsBadResponse() {
        var src = new MemorySource((a, c, r) -> {
            throw new IllegalStateException("io");
        });
        var r = src.retrieve(EvidenceQuery.structured(Map.of("code", "600519")), scope("local"));
        assertEquals(EvidenceStatus.BAD_RESPONSE, r.status());
    }
}
