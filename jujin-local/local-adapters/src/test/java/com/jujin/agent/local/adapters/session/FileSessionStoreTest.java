package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话三态 + 事件流。
 *
 * <p>最要紧的两条：**三态互相独立**（8 种组合都得能表达），
 * 以及 **`live` 不落盘**（落盘就会在崩溃后说谎）。
 */
class FileSessionStoreTest {

    private static final String ACC = "local";
    private static final long STALE = 60_000;

    private static Path dir() {
        try {
            return Files.createTempDirectory("session-test");
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static EventProtocol.Envelope env(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, 1_700_000_000_000L + seq, data);
    }

    // ── exists ──────────────────────────────────────────────

    @Test
    void existsFollowsStorage(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        assertFalse(store.exists(ACC, "s1"), "没写过就不存在");

        store.append(ACC, "s1", env(1, "turn_started", Map.of("turn", 1)));
        assertTrue(store.exists(ACC, "s1"));
    }

    // ── visible ─────────────────────────────────────────────

    @Test
    void visibleDefaultsTrueAndArchivesWithoutDeleting(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        assertTrue(store.visible(ACC, "s1"), "默认可见");

        store.setVisible(ACC, "s1", false);
        assertFalse(store.visible(ACC, "s1"), "归档后不可见");
        assertTrue(store.exists(ACC, "s1"), "**归档 ≠ 删除** —— 必须还能恢复");
        assertFalse(store.events(ACC, "s1").isEmpty(), "事件仍在");
    }

    /** 引用随 message 事件持久化，重新打开会话仍能回放 [E#] 来源。 */
    @Test
    void messageCitationsSurviveReopen(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var citation = new AgentCitation("E1", "https://a.example", "标题", "原文",
            "example.com", "2026-11-10", "摘要", 2, 6);
        store.appendMessage(ACC, "s1", "assistant", "结论 [E1]", List.of(citation), 1, 1_700_000_000_000L);

        var reopened = new SessionStore(new FileSessionRepository(dir));
        var messages = reopened.messages(ACC, "s1");
        assertEquals(1, messages.size());
        assertEquals("结论 [E1]", messages.get(0).text());
        assertEquals(1, messages.get(0).citations().size());
        assertEquals("E1", messages.get(0).citations().get(0).id());
        assertEquals("https://a.example", messages.get(0).citations().get(0).url());
        assertEquals("example.com", messages.get(0).citations().get(0).siteName());
        assertEquals("2026-11-10", messages.get(0).citations().get(0).publishedAt());
        assertEquals("摘要", messages.get(0).citations().get(0).summary());
        assertEquals(2, messages.get(0).citations().get(0).startIndex());
        assertEquals(6, messages.get(0).citations().get(0).endIndex());
    }

    /** message 的 stop/kind/usable 元数据随事件持久化，历史 API 能恢复。 */
    @Test
    void messageStatusMetadataSurvivesReopen(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, "s-meta", null);
        rec.message("assistant", "我不能协助", List.of(), "REFUSAL", "REFUSAL", false);

        var reopened = new SessionStore(new FileSessionRepository(dir));
        var message = reopened.messages(ACC, "s-meta").get(0);
        assertEquals("REFUSAL", message.stop());
        assertEquals("REFUSAL", message.kind());
        assertFalse(message.usable());
    }

    // ── live ────────────────────────────────────────────────

    /** `live` 不落盘：重开一个 store 后必须为 false（否则崩溃后会说谎）。 */
    @Test
    void liveIsMemoryOnly(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        store.heartbeat(ACC, "s1");
        assertTrue(store.live(ACC, "s1", STALE));

        var reopened = new SessionStore(new FileSessionRepository(dir));
        assertTrue(reopened.exists(ACC, "s1"));
        assertFalse(reopened.live(ACC, "s1", STALE), "进程重启后 live 必须归 false");
    }

    @Test
    void staleHeartbeatTurnsLiveOff() throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir()));
        store.heartbeat(ACC, "s1");
        assertTrue(store.live(ACC, "s1", 50));
        Thread.sleep(80);
        assertFalse(store.live(ACC, "s1", 50), "心跳过期即不活跃");
        assertTrue(store.liveSessionIds(ACC).isEmpty(), "惰性清理生效");
    }

    @Test
    void markDeadClearsLive() {
        var store = new SessionStore(new FileSessionRepository(dir()));
        store.heartbeat(ACC, "s1");
        store.markDead(ACC, "s1");
        assertFalse(store.live(ACC, "s1", STALE));
    }

    // ── 三态正交（8 种组合里挑真实存在的）──────────────────────

    /** 后台任务在跑但用户不想看见：exists ✓ visible ✗ live ✓ */
    @Test
    void combination_backgroundInvisibleLive(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "bg", env(1, "turn_started", Map.of()));
        store.setVisible(ACC, "bg", false);
        store.heartbeat(ACC, "bg");

        var s = store.state(ACC, "bg", STALE);
        assertTrue(s.exists());
        assertFalse(s.visible());
        assertTrue(s.live());
    }

    /** 历史会话：exists ✓ visible ✓ live ✗ */
    @Test
    void combination_historyVisibleNotLive(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "h", env(1, "turn_started", Map.of()));

        var s = store.state(ACC, "h", STALE);
        assertTrue(s.exists());
        assertTrue(s.visible());
        assertFalse(s.live());
    }

    // ── 事件流 ──────────────────────────────────────────────

    @Test
    void eventsRoundTripInSeqOrder(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of("turn", 1)));
        store.append(ACC, "s1", env(2, "model_responded", Map.of("turn", 1, "toolCalls", 1)));
        store.append(ACC, "s1", env(3, "finished", Map.of("reason", "MODEL_DONE")));

        var events = store.events(ACC, "s1");
        assertEquals(3, events.size());
        assertEquals(List.of(1L, 2L, 3L), events.stream().map(EventProtocol.Envelope::seq).toList());
        assertEquals("finished", events.get(2).type());
        assertEquals("MODEL_DONE", events.get(2).data().get("reason"));
    }

    /** 按 seq 幂等：重复追加被忽略 —— 这是"重放式恢复"的前提。 */
    @Test
    void duplicateSeqIsIgnored(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        store.append(ACC, "s1", env(2, "tool_started", Map.of("tool", "x")));
        store.append(ACC, "s1", env(2, "tool_started", Map.of("tool", "y")));   // 重复 seq

        var events = store.events(ACC, "s1");
        assertEquals(2, events.size(), "重复 seq 不得写入");
        assertEquals("x", events.get(1).data().get("tool"), "保留先写入的那条");
    }

    @Test
    void eventsAfterSupportsReconnect(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        for (int i = 1; i <= 5; i++) store.append(ACC, "s1", env(i, "turn_started", Map.of("n", i)));

        var tail = store.eventsAfter(ACC, "s1", 3);
        assertEquals(List.of(4L, 5L), tail.stream().map(EventProtocol.Envelope::seq).toList());
    }

    @Test
    void corruptLineIsSkipped(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        var file = dir.resolve("accounts/local/sessions/s1/events.jsonl");
        Files.writeString(file, "{ 坏行\n", java.nio.charset.StandardCharsets.UTF_8,
            java.nio.file.StandardOpenOption.APPEND);
        store.append(ACC, "s1", env(2, "finished", Map.of()));

        assertEquals(2, store.events(ACC, "s1").size(), "坏行跳过，好行都在");
    }

    // ── turn 级状态（与 session 三态是两层）────────────────────

    @Test
    void turnStatePersistsAcrossReopen(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        store.setTurnState(ACC, "s1", SessionStore.TurnState.AWAITING_USER, 2, 1_700_000_000_100L);

        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState(ACC, "s1"));

        var reopened = new SessionStore(new FileSessionRepository(dir));
        assertEquals(SessionStore.TurnState.AWAITING_USER, reopened.turnState(ACC, "s1"),
            "挂起状态必须跨进程存活 —— 否则用户在下一轮回答时接不上");
    }

    @Test
    void turnStateDefaultsToIdle() {
        assertEquals(SessionStore.TurnState.IDLE, new SessionStore(new FileSessionRepository(dir())).turnState(ACC, "none"));
    }

    /** 一个 live 会话里某 turn 可以是 awaiting_user —— 两层不合并。 */
    @Test
    void liveAndAwaitingCanCoexist(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        store.setTurnState(ACC, "s1", SessionStore.TurnState.AWAITING_USER, 2, 1L);
        store.heartbeat(ACC, "s1");

        assertTrue(store.live(ACC, "s1", STALE), "会话是活的");
        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState(ACC, "s1"), "turn 在等用户");
    }

    // ── 列表与账户隔离 ───────────────────────────────────────

    @Test
    void sessionsListedPerAccount(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append("local", "s1", env(1, "turn_started", Map.of()));
        store.append("local", "s2", env(1, "turn_started", Map.of()));
        store.append("family", "s3", env(1, "turn_started", Map.of()));

        assertEquals(2, store.sessions("local").size());
        assertEquals(1, store.sessions("family").size());
        assertEquals("s3", store.sessions("family").get(0).sessionId());
    }

    @Test
    void metaReportsCountsAndTurnState(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "turn_started", Map.of()));
        store.setTurnState(ACC, "s1", SessionStore.TurnState.RUNNING, 2, 1_700_000_000_200L);
        // RUNNING 现在要**有存活租约**才算数（否则读成 INTERRUPTED，见下面那条崩溃用例）
        store.heartbeat(ACC, "s1");

        var meta = store.readMeta(ACC, "s1");
        assertNotNull(meta);
        assertEquals(2, meta.eventCount());
        assertEquals(SessionStore.TurnState.RUNNING, meta.turnState());
        assertTrue(meta.visible());
    }

    // ── 崩溃后的 RUNNING 必须被读成「已中断」（2026-11-09）──────────

    /**
     * 进程在轮次中途崩溃：事件流里最后一条仍是 RUNNING，而 `live` 注册表（内存）随进程消失。
     * 不做校正的话前端会永远转圈 —— 库里说在跑，实际没人跑。
     */
    @Test
    void runningStateWithoutLiveLeaseReadsAsInterrupted(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "message", Map.of("role", "user")));
        store.setTurnState(ACC, "s1", SessionStore.TurnState.RUNNING, 2, 1L);

        // 重启：新的 store 实例 = 空的 live 注册表
        var reopened = new SessionStore(new FileSessionRepository(dir));
        assertEquals(SessionStore.TurnState.INTERRUPTED, reopened.turnState(ACC, "s1"),
            "RUNNING 但没有存活心跳 ⇒ 应读成 INTERRUPTED");
        // 事件流本身不改：真相（没人跑）由 live 决定，写进文件反而会说谎
        assertEquals(SessionStore.TurnState.RUNNING, reopened.storedTurnState(ACC, "s1"));
    }

    /** 反向：心跳仍在有效期内 ⇒ 就是 RUNNING（不能把正在跑的轮次判死）。 */
    @Test
    void runningStateWithFreshHeartbeatStaysRunning(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "message", Map.of("role", "user")));
        store.setTurnState(ACC, "s1", SessionStore.TurnState.RUNNING, 2, 1L);
        store.heartbeat(ACC, "s1");

        assertEquals(SessionStore.TurnState.RUNNING, store.turnState(ACC, "s1"));
    }

    /** 心跳过期（阈值传 0）⇒ INTERRUPTED；AWAITING_USER 不受影响（它本来就不需要租约）。 */
    @Test
    void expiredHeartbeatReadsAsInterruptedButAwaitingUserDoesNot(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, "s1", env(1, "message", Map.of("role", "user")));
        store.setTurnState(ACC, "s1", SessionStore.TurnState.RUNNING, 2, 1L);
        store.heartbeat(ACC, "s1");

        Thread.sleep(5);
        assertEquals(SessionStore.TurnState.INTERRUPTED, store.turnState(ACC, "s1", 0));

        store.setTurnState(ACC, "s1", SessionStore.TurnState.AWAITING_USER, 3, 2L);
        assertEquals(SessionStore.TurnState.AWAITING_USER, store.turnState(ACC, "s1", 0),
            "挂起等答复不是中断");
    }

    @Test
    void sessionsWithQueuesScansTheAccountsRoot() {
        Path root = dir();
        var store = new FileSessionRepository(root);
        store.saveQueue(ACC, "queued-1", new SessionStore.SavedQueue(List.of(), true));
        store.saveQueue("family", "queued-2", new SessionStore.SavedQueue(List.of(), true));
        var found = store.sessionsWithQueues();
        assertTrue(found.contains(SessionKey.of(ACC, "queued-1")), found.toString());
        assertTrue(found.contains(SessionKey.of("family", "queued-2")), found.toString());
    }
}
