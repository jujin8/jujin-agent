package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 预计算后台作业的提交语义。
 *
 * <p>缺陷形态与回测侧同源：{@code eventBus.publishEvent(PrecomputeCompleted)} 写在 try 里，
 * 它一抛（订阅方抛错、总线已关），就落进 catch 发出 {@code PrecomputeFailed} ——
 * 一次**跑完并已落库**的预计算被广播成失败，前端据此报错、用户重跑一遍。
 *
 * <p>现在"完成"走作用域内的延迟动作：成功才发、炸了只记日志；
 * "失败"仍留在 catch 里 —— 作用域失败会丢弃延迟动作，而失败通知恰恰必须发出去。
 */
class PrecomputeJobScopeTest {

    @Test
    void completedNotificationFailureDoesNotReportFailure() {
        var failed = new AtomicReference<Exception>();
        var completedCalled = new AtomicBoolean();

        assertDoesNotThrow(() -> AnalysisPrecomputeHandlers.runJob(
            () -> { },                                            // 作业成功
            () -> { completedCalled.set(true); throw new IllegalStateException("订阅方炸了"); },
            failed::set));

        assertTrue(completedCalled.get(), "完成通知应被尝试");
        assertNull(failed.get(), "通知失败不能被当成作业失败");
    }

    @Test
    void workFailureSendsFailureNotificationAndDropsCompleted() {
        var failed = new AtomicReference<Exception>();
        var completedCalled = new AtomicBoolean();

        AnalysisPrecomputeHandlers.runJob(
            () -> { throw new IllegalStateException("预计算炸了"); },
            () -> completedCalled.set(true),
            failed::set);

        assertFalse(completedCalled.get(), "作业失败时不得广播完成");
        assertNotNull(failed.get(), "必须广播失败");
        assertEquals("预计算炸了", failed.get().getMessage());
    }

    /** 失败通知自己抛错，也不能把异常漏出后台线程之外。 */
    @Test
    void failureNotificationErrorDoesNotEscape() {
        assertThrows(IllegalStateException.class, () -> AnalysisPrecomputeHandlers.runJob(
            () -> { throw new IllegalStateException("作业炸了"); },
            () -> { },
            e -> { throw new IllegalStateException("总线也炸了"); }));
    }
}
