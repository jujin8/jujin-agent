package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 对话历史 = 事件流的投影。
 *
 * <p>这是删掉 `ChatMemory` 的替代方案，所以三条性质必须成立：
 * 正文与事件**同一条时间线** · 顺序正确 · 只读得到本账户本会话的。
 */
class SessionMessagesTest {

    private static final String ACC = "local";

    @Test
    void messagesRoundTripInOrder(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, Sessions.main());
        rec.message("user", "茅台多少钱");
        rec.message("assistant", "1680.50");

        var msgs = store.messages(ACC, Sessions.main());
        assertEquals(2, msgs.size());
        assertEquals("user", msgs.get(0).role());
        assertEquals("茅台多少钱", msgs.get(0).text());
        assertEquals("assistant", msgs.get(1).role());
        assertEquals("1680.50", msgs.get(1).text());
    }

    /** 正文与 turn 状态、进度共享同一序列 —— 不会出现"历史有、事件流没有"。 */
    @Test
    void messagesShareOneTimelineWithEvents(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, Sessions.main());
        rec.beginTurn();
        rec.message("user", "诊断一下");
        rec.progress("diagnosis_node", Map.of("node", "a"));
        rec.message("assistant", "结论");
        rec.endTurn();

        var events = store.events(ACC, Sessions.main());
        var seqs = events.stream().map(EventProtocol.Envelope::seq).toList();
        assertEquals(seqs.size(), seqs.stream().distinct().count(), "seq 唯一");
        for (int i = 1; i < seqs.size(); i++) {
            assertTrue(seqs.get(i) > seqs.get(i - 1), "seq 递增");
        }
        assertEquals(2, store.messages(ACC, Sessions.main()).size(), "只挑 message 事件");
    }

    /** 跨账户不可见。 */
    @Test
    void messagesAreAccountScoped(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, Sessions.main()).message("user", "只属于 local");

        assertTrue(store.messages("family", Sessions.main()).isEmpty());
        assertEquals(1, store.messages(ACC, Sessions.main()).size());
    }

    /** 空正文不伪造：null 变成空串，但不是"没有这条消息"。 */
    @Test
    void nullTextBecomesEmptyNotMissing(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, Sessions.main()).message("assistant", null);

        var msgs = store.messages(ACC, Sessions.main());
        assertEquals(1, msgs.size());
        assertEquals("", msgs.get(0).text());
    }

    /** 归档（visible=false）之后事件仍在 —— 这是"改为归档而非物理删除"的依据。 */
    @Test
    void archivedSessionKeepsMessages(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, Sessions.main()).message("user", "留档用的");
        store.setVisible(ACC, Sessions.main(), false);

        assertFalse(store.visible(ACC, Sessions.main()), "列表里看不到");
        assertEquals(1, store.messages(ACC, Sessions.main()).size(), "但消息还在");
    }
}
