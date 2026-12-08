package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 事件流的**保留策略**：只删可再生的东西。
 *
 * <p>流式增量逐 token 写，一轮几百条，内容已被同一轮结束时的 {@code message} 覆盖。
 * 文件只增不减，长会话几十 MB，而读事件流是整文件加载。
 *
 * <p>这里钉住边界：**只删 {@code model_delta}**——消息、状态、工具事件、进度轨迹都不许动，
 * 否则客户端手里旧的 {@code after} 会接不上，等于把"没有缺口"这个前提打掉了。
 */
class SessionCompactionTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    /** 造一条足够大的事件流：一堆增量 + 少量语义事件。 */
    private static void fill(SessionStore store, int deltas) {
        long seq = 0;
        store.append(ACC, SID, env(++seq, "turn_state", Map.of("state", "RUNNING")));
        for (int i = 0; i < deltas; i++) {
            store.append(ACC, SID, env(++seq, "model_delta",
                Map.of("text", "x".repeat(200))));
        }
        store.append(ACC, SID, env(++seq, "message", Map.of("role", "assistant", "text", "最终答案")));
        store.append(ACC, SID, env(++seq, "diagnosis_node", Map.of("label", "技术面", "progress", 30)));
        store.append(ACC, SID, env(++seq, "turn_state", Map.of("state", "IDLE")));
    }

    private static EventProtocol.Envelope env(long seq, String type, Map<String, Object> data) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, type, seq, data);
    }

    private static long fileSize(SessionStore store, Path dir) throws Exception {
        return Files.size(dir.resolve("accounts").resolve(ACC)
            .resolve("sessions").resolve(SID).resolve("events.jsonl"));
    }

    @Test
    void compactionDropsOnlyDeltas(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        fill(store, 12_000);   // ≈2.4MB，超过阈值

        var before = store.events(ACC, SID);
        assertTrue(before.size() > 12_000);
        assertTrue(store.compactIfNeeded(ACC, SID), "超过阈值应触发压缩");

        var after = store.events(ACC, SID);
        assertTrue(after.stream().noneMatch(e -> "model_delta".equals(e.type())),
            "增量应被清掉");
        assertTrue(after.stream().anyMatch(e -> "message".equals(e.type())),
            "消息是事实，不能删");
        assertTrue(after.stream().anyMatch(e -> "turn_state".equals(e.type())));
        assertTrue(after.stream().anyMatch(e -> "diagnosis_node".equals(e.type())),
            "进度轨迹不可再生，不能删");
    }

    /** 压缩后还能继续写（去重集合要重建，否则新事件会被误判成重复）。 */
    @Test
    void appendStillWorksAfterCompaction(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        fill(store, 12_000);
        store.compactIfNeeded(ACC, SID);

        int before = store.events(ACC, SID).size();
        store.append(ACC, SID, env(99_999, "message", Map.of("role", "user", "text", "继续")));
        assertEquals(before + 1, store.events(ACC, SID).size(), "压缩后新事件必须能落盘");
    }

    /** 没到阈值不动文件（避免每轮都重写）。 */
    @Test
    void smallSessionIsNotRewritten(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        fill(store, 10);

        assertFalse(store.compactIfNeeded(ACC, SID), "小会话不该被重写");
    }
}
