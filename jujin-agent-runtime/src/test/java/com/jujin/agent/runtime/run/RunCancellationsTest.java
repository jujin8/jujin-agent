package com.jujin.agent.runtime.run;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 取消信号登记处的三条语义：登记不重置、取消只算第一次、未知 id 一律未取消。 */
class RunCancellationsTest {

    @Test
    void unknownRunIsNotCancelled() {
        var c = new RunCancellations();
        assertFalse(c.isCancelled("r-never-armed"), "没登记 ≠ 已取消");
        assertFalse(c.isCancelled(null));
    }

    @Test
    void cancelIsOneShotAndSticky() {
        var c = new RunCancellations();
        var id = RunId.of("r-1");
        c.arm(id);
        assertFalse(c.isCancelled(id.value()));

        assertTrue(c.cancel(id), "第一次取消应返回 true（调用方据此只记一次）");
        assertFalse(c.cancel(id), "重复取消返回 false");
        assertTrue(c.isCancelled(id.value()), "取消是粘性的，不会被重复取消清掉");
    }

    /** 重新 arm 不得把已置位的旗标清零 —— 否则取消会在提交路径上被悄悄撤销。 */
    @Test
    void armingAgainDoesNotResetTheFlag() {
        var c = new RunCancellations();
        var id = RunId.of("r-2");
        c.arm(id);
        c.cancel(id);
        c.arm(id);
        assertTrue(c.isCancelled(id.value()));
    }

    /** 结束必须清理：run 按天累积，只 arm 不清会在长跑进程里越积越多。 */
    @Test
    void clearRemovesTheFlag() {
        var c = new RunCancellations();
        var id = RunId.of("r-3");
        c.arm(id);
        c.cancel(id);
        c.clear(id);
        assertEquals(0, c.size());
        assertFalse(c.isCancelled(id.value()));
    }
}
