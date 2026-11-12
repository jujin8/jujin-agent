package com.jujin.agent.harness.loop;

import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.session.SessionStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 运行态 key 的账户维度不能靠“记得传”——编译器离开后，重载就是复活后门。
 *
 * <p>3A 把 running/cancel/queue/approval/live 全部改成 {@code SessionKey}；
 * 3D 删除所有“账户从 RequestContext 现场取”的兼容单参重载。这里用反射把
 * **签名**钉死：如果以后有人为了“调用方便”再补一个 `(String sessionId)`，
 * 测试会立刻红，而不是等两个账户撞在一起才发现。
 */
class AccountKeyGuardTest {

    @Test
    void noBareSessionIdOverloads() {
        for (Class<?> type : new Class<?>[]{
            TurnRunner.class, AsyncTurns.class, TurnFactory.class,
            TurnQueue.class, SteerMailbox.class, ApprovalGrants.class, SessionStore.class}) {
            for (Method m : type.getDeclaredMethods()) {
                if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != String.class) continue;
                if (!ACCOUNT_SENSITIVE_NAMES.contains(m.getName())) continue;
                throw new AssertionError(type.getSimpleName() + " 又出现了裸 sessionId 重载："
                    + m.getName() + "(String)；账户必须显式传入");
            }
        }
    }

    /** 只针对“账户/会话作用域”的方法；普通业务单参 String 方法不在约束内。 */
    private static final java.util.Set<String> ACCOUNT_SENSITIVE_NAMES = java.util.Set.of(
        "cancel", "isCancelled", "isRunning", "interrupt", "isQueuePaused", "queuedCount",
        "steeringCount", "pause", "resume", "isPaused", "poll", "size", "peekAll",
        "heartbeat", "live", "idleMs", "stalled", "markDead", "grant", "revoke",
        "isGranted", "granted", "clear");

    @Test
    void approvalGrantsRejectLegacyTwoStringOverload() {
        assertThrows(NoSuchMethodException.class,
            () -> ApprovalGrants.class.getDeclaredMethod("grant", String.class, String.class));
        assertThrows(NoSuchMethodException.class,
            () -> ApprovalGrants.class.getDeclaredMethod("isGranted", String.class, String.class));
    }
}
