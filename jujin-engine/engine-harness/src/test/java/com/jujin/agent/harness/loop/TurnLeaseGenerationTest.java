package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.storage.AccountContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 租约代数围栏：旧 generation 的迟到收尾/心跳不能影响新轮取消或卡住标记。 */
class TurnLeaseGenerationTest {

    private static final SessionKey KEY =
        SessionKey.of(AccountContext.LOCAL_ID, "s-lease-generation");

    @Test
    void staleGenerationCannotClearNewCancelOrStall() {
        var leases = new InMemoryTurnLeaseStore();
        assertTrue(leases.tryStart(KEY, 1L));
        assertTrue(leases.cancel(KEY));
        leases.clearCancel(KEY, 2L);
        assertTrue(leases.isCancelled(KEY), "错误 generation 不能清除当前 Stop");
        leases.clearCancel(KEY, 1L);
        assertFalse(leases.isCancelled(KEY));

        assertTrue(leases.markStall(KEY, 1L));
        assertFalse(leases.markStall(KEY, 1L), "同一段卡住只通知一次");
        leases.clearStall(KEY, 2L);
        assertFalse(leases.markStall(KEY, 1L), "错误 generation 的 clearStall 不能清标记");
        leases.clearStall(KEY, 1L);
        assertTrue(leases.markStall(KEY, 1L));

        leases.finish(KEY, 1L);
        assertFalse(leases.markStall(KEY, 1L), "租约释放后旧心跳不能打 stall 标记");

        assertTrue(leases.tryStart(KEY, 2L));
        leases.clearStall(KEY, 2L);
        assertTrue(leases.markStall(KEY, 2L));
        leases.clearStall(KEY, 1L);
        assertFalse(leases.markStall(KEY, 2L), "旧 generation 不能清掉新轮 stall 标记");
        leases.clearStall(KEY, 2L);
        assertFalse(leases.markStall(KEY, 1L), "旧 generation 不能给新租约打标记");
        assertTrue(leases.markStall(KEY, 2L));
    }
}
