package com.jujin.agent.harness.loop;

import com.jujin.agent.data.AccountContext;
import com.jujin.agent.data.session.SessionStore;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.agent.AgentTurn;
import com.jujin.agent.harness.approval.ApprovalGrants;
import com.jujin.agent.harness.session.SessionHub;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 待确认的**过期提示**。
 *
 * <p>挂在 AWAITING_USER 上的会话可以无限期等下去 —— 用户可能真的在忙，所以不能自动取消。
 * 但也不能装作它还新鲜：一张十分钟前的审批卡片，后面接的可能是已经变化的价格。
 *
 * <p>提示的时机是**新一轮开始**那一刻（我们唯一自然的交互点），不为此单起定时器扫全库。
 */
class ApprovalExpiryTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s-appr";

    /** 过期阈值给 10 分钟；测"新鲜"用 5 秒前、测"过期"用 20 分钟前，不依赖配置。 */
    private static TurnFactory factory(SessionStore store, TurnQueue queue) {
        var turns = new TurnRunner(store, new SessionHub(store));
        return new TurnFactory(turns, new AsyncTurns(turns),
            new AgentTurn(new AbilityCatalog(List.of()), null),
            new ApprovalGrants(), store, queue, 600_000);
    }

    /** 让会话停在"等用户确认"上（改一条 turn_state 即可，规则只看它）。 */
    private static void awaitUser(SessionStore store, long at) {
        store.append(ACC, SID, new com.jujin.agent.runtime.EventProtocol.Envelope(
            com.jujin.agent.runtime.EventProtocol.VERSION, 900, "turn_state", at,
            java.util.Map.of("state", "AWAITING_USER")));
    }

    @Test
    void awaitingSinceIsDerivedFromTheLastTurnState(@TempDir Path dir) {
        var store = new SessionStore(dir);
        assertTrue(store.awaitingSinceMs(ACC, SID) < 0, "没有 turn_state 时不在等待");

        awaitUser(store, 1_000);
        assertEquals(1_000, store.awaitingSinceMs(ACC, SID));

        // 新一轮开始（RUNNING）→ 不再"在等"
        store.append(ACC, SID, new com.jujin.agent.runtime.EventProtocol.Envelope(
            com.jujin.agent.runtime.EventProtocol.VERSION, 901, "turn_state", 2_000,
            java.util.Map.of("state", "RUNNING")));
        assertTrue(store.awaitingSinceMs(ACC, SID) < 0);
    }

    /** 等太久 → 新一轮开始时推一条 approval_expired（不自动取消）。 */
    /** 等后台那一轮收尾，否则 TempDir 会在它还在写盘时被删（JUnit 会报 failed to close）。 */
    private static void awaitSettled(SessionStore store) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            var st = store.storedTurnState(ACC, SID);
            if (st != null && st != SessionStore.TurnState.RUNNING) return;
            Thread.sleep(20);
        }
    }

    @Test
    void staleApprovalIsAnnouncedOnTheNextTurn(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var f = factory(store, new TurnQueue());
        awaitUser(store, System.currentTimeMillis() - 20 * 60_000);   // 20 分钟前

        f.submitInteractive(AccountContext.local(), SID, "算了，换个思路", false);
        awaitSettled(store);

        var expired = store.events(ACC, SID).stream()
            .filter(e -> "approval_expired".equals(e.type())).toList();
        assertEquals(1, expired.size(), "过期要提示");
        assertTrue(((Number) expired.get(0).data().get("ageSeconds")).longValue() >= 20 * 60);
        assertTrue(String.valueOf(expired.get(0).data().get("hint")).contains("重新发起"),
            "要告诉用户怎么办，而不只是说'过期了'");
    }

    /** 刚等一会儿不算过期 —— 用户正在看卡片，这时候提示是打扰。 */
    @Test
    void freshApprovalIsNotAnnounced(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var f = factory(store, new TurnQueue());
        awaitUser(store, System.currentTimeMillis() - 5_000);          // 5 秒前

        f.submitInteractive(AccountContext.local(), SID, "我再补一个条件", false);
        awaitSettled(store);

        assertTrue(store.events(ACC, SID).stream()
            .noneMatch(e -> "approval_expired".equals(e.type())));
    }

    /** 没有待确认的会话不该冒出这个事件。 */
    @Test
    void noApprovalNoAnnouncement(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var f = factory(store, new TurnQueue());

        f.submitInteractive(AccountContext.local(), SID, "你好", false);
        awaitSettled(store);

        assertTrue(store.events(ACC, SID).stream()
            .noneMatch(e -> "approval_expired".equals(e.type())));
    }
}
