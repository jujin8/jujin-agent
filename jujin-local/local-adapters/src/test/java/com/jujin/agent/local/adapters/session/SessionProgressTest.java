package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.event.SessionEventType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **进展**与**存活**是两件事。
 *
 * <p>心跳只回答"这一轮还在跑（线程没死）"：一个卡在工具里的轮次照样有心跳，
 * 界面上就是永远转圈。所以进展只能由**实质事件**刷新 —— cindy 的规则：
 * 传输层/用量心跳不算，只有实质文字才算。
 */
class SessionProgressTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    private static EventProtocol.Envelope env(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, seq, data);
    }

    @Test
    void substantiveEventsCountAsProgress(@TempDir Path dir) throws Exception {
        for (String type : new String[] {"turn_started", "turn_state", "model_responded",
            "tool_started", "tool_finished", "message", "steer_applied", "finished"}) {
            var store = new SessionStore(new FileSessionRepository(dir.resolve(type)));
            store.append(ACC, SID, env(1, type, Map.of()));
            assertTrue(store.idleMs(ACC, SID, System.currentTimeMillis()) >= 0,
                type + " 应该算进展");
        }
    }

    /** 流式增量：空串/纯空白**不算**进展（否则模型一直吐空格就永远不判卡住）。 */
    @Test
    void blankDeltasAreNotProgress(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, SID, env(1, "model_delta", Map.of("text", "   ")));
        assertEquals(-1, store.idleMs(ACC, SID, System.currentTimeMillis()), "空白增量不算进展");

        store.append(ACC, SID, env(2, "model_delta", Map.of("text", "茅")));
        assertTrue(store.idleMs(ACC, SID, System.currentTimeMillis()) >= 0, "有实质文字才算");
    }

    /** 旁支事件（进度、未知类型）不算 —— 它们不能证明主流程在动。 */
    @Test
    void sideChannelEventsAreNotProgress(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.append(ACC, SID, env(1, "diagnosis_node", Map.of("progress", 30)));
        store.append(ACC, SID, env(2, "turn_stalled", Map.of("idleMs", 300000)));
        assertEquals(-1, store.idleMs(ACC, SID, System.currentTimeMillis()));
    }

    /** 规则本身可单测（放协议层，写入方不各写一份）。 */
    @Test
    void progressSignalRule() {
        assertTrue(SessionEventType.isProgressSignal("tool_finished", Map.of()));
        assertTrue(SessionEventType.isProgressSignal("model_delta", Map.of("text", "文")));
        assertFalse(SessionEventType.isProgressSignal("model_delta", Map.of("text", "")));
        assertFalse(SessionEventType.isProgressSignal("model_delta", Map.of()));
        assertFalse(SessionEventType.isProgressSignal("context_compressed", Map.of()));
        assertFalse(SessionEventType.isProgressSignal("unknown_thing", Map.of()));
        assertFalse(SessionEventType.isProgressSignal(null, Map.of()));
    }

    /** stalled 的判定：既要有心跳（活着），又确实很久没进展。 */
    @Test
    void stalledNeedsBothLivenessAndSilence(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        long now = System.currentTimeMillis();

        // 没有心跳：不算 stalled（那是"进程没了"，由 INTERRUPTED 负责）
        assertTrue(store.idleMs(ACC, SID, now) < 0);
        assertFalse(store.stalled(ACC, SID, 1_000, now));

        // 有心跳 + 刚有进展：不 stalled
        store.heartbeat(ACC, SID);
        store.append(ACC, SID, env(1, "tool_started", Map.of()));
        assertFalse(store.stalled(ACC, SID, 1_000, System.currentTimeMillis()));

        // 有心跳 + 很久没进展：stalled
        assertTrue(store.stalled(ACC, SID, 1_000, System.currentTimeMillis() + 5_000));
    }
}
