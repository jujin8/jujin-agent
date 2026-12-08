package com.jujin.agent.harness.loop;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.context.ContextDigest;
import com.jujin.agent.runtime.context.DigestSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨轮历史的**压缩与降级**。
 *
 * <p>三条必须成立的：摘要在就先用摘要（不是丢）；摘要失败保留**旧**摘要并降级为丢旧；
 * 新增不够多就先别摘（滞后带），避免"多一句就调一次模型"。
 */
class ConversationDigestTest {

    private static final String ACC = "local";
    private static final String SID = "s-digest";

    private static SessionRecorder recorder(SessionStore store) {
        return new SessionRecorder(store, ACC, SID, e -> { });
    }

    /** 造 n 轮对话，每轮 user + assistant，各约 len 字符。 */
    private static void talk(SessionStore store, int n, int len) {
        var r = recorder(store);
        for (int i = 0; i < n; i++) {
            r.message("user", "问题" + i + "：" + "问".repeat(len));
            r.message("assistant", "回答" + i + "：" + "答".repeat(len));
        }
    }

    private static List<String> texts(List<AgentMessage> msgs) {
        return msgs.stream().map(AgentMessage::text).toList();
    }

    /** 超预算且够一次摘要：生成摘要事件，历史里用摘要代替被丢的那段。 */
    @Test
    void summarizesInsteadOfDropping(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        talk(store, 6, 1000);                       // ≈ 12k 字符
        var seen = new ArrayList<String>();

        DigestSupport digests = (prev, dropped) -> {
            seen.add(String.valueOf(prev));
            return "摘要：用户问过 600519，现价 1444.99 元";
        };

        var history = TurnRunner.conversationHistory(recorder(store), 4_000, digests, 1_000);

        assertFalse(seen.isEmpty(), "应该调用过摘要");
        assertTrue(texts(history).get(0).startsWith(ContextDigest.PREFIX), "摘要排在最前面");
        assertTrue(texts(history).get(0).contains("1444.99"), "摘要内容要保留");
        assertTrue(store.events(ACC, SID).stream()
                .anyMatch(e -> "context_digest".equals(e.type())),
            "摘要要落成事件（否则下次重启就没了）");
    }

    /** 第二次超预算：拿**旧摘要**去合并，而不是重摘全文。 */
    @Test
    void digestRollsForward(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        talk(store, 6, 1000);
        var prevSeen = new ArrayList<String>();
        DigestSupport first = (prev, dropped) -> { prevSeen.add(String.valueOf(prev)); return "第一版摘要"; };
        TurnRunner.conversationHistory(recorder(store), 4_000, first, 1_000);

        talk(store, 6, 1000);                        // 再聊六轮
        var prevSeen2 = new ArrayList<String>();
        DigestSupport second = (prev, dropped) -> { prevSeen2.add(String.valueOf(prev)); return "第二版摘要"; };
        var history = TurnRunner.conversationHistory(recorder(store), 4_000, second, 1_000);

        assertTrue(prevSeen2.get(0).contains("第一版摘要"),
            "第二版摘要要把第一版作为输入（摘要链不能断），实际: " + prevSeen2);
        assertTrue(texts(history).get(0).contains("第二版摘要"));
        assertFalse(texts(history).stream().anyMatch(t -> t.contains("第一版摘要")),
            "新摘要覆盖旧摘要，不能两份都在");
    }

    /** 摘要失败：**保留旧摘要**（不能静默丢），并记一条 degraded 事件。 */
    @Test
    void failedDigestKeepsTheOldOneAndDegrades(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        talk(store, 6, 1000);
        TurnRunner.conversationHistory(recorder(store), 4_000,
            (prev, dropped) -> "旧版摘要：600519 现价 1444.99", 1_000);

        talk(store, 6, 1000);
        var history = TurnRunner.conversationHistory(recorder(store), 4_000,
            (prev, dropped) -> null, 1_000);          // 第二次失败

        assertTrue(texts(history).get(0).contains("1444.99"),
            "失败也必须保留旧摘要 —— 它是已经压缩过的有效状态");
        assertTrue(store.events(ACC, SID).stream().anyMatch(e ->
                "context_digest".equals(e.type()) && Boolean.TRUE.equals(e.data().get("degraded"))),
            "降级要留痕");
    }

    /** 摘要抛异常也不许把这一轮搞死。 */
    @Test
    void digestExceptionFallsBack(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        talk(store, 6, 1000);

        var history = assertDoesNotThrow(() -> TurnRunner.conversationHistory(
            recorder(store), 4_000, (prev, dropped) -> { throw new IllegalStateException("上游 500"); }, 1_000));
        assertFalse(history.isEmpty(), "降级后仍要有历史");
    }

    /** 滞后带：新增不够多就先原样发，不为几百字再调一次模型。 */
    @Test
    void hysteresisSkipsTinyIncrements(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        talk(store, 6, 300);                         // ≈ 3.6k
        var calls = new ArrayList<String>();
        DigestSupport digests = (prev, dropped) -> { calls.add("x"); return "摘要"; };

        var history = TurnRunner.conversationHistory(recorder(store), 3_000, digests, 100_000);

        assertTrue(calls.isEmpty(), "阈值这么高不该调用摘要");
        assertFalse(history.isEmpty(), "但历史照常给出（略超预算）");
    }

    /** 没接摘要口时退回原来的"丢旧"。 */
    @Test
    void withoutDigestItJustDrops(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        talk(store, 6, 1000);

        var history = TurnRunner.conversationHistory(recorder(store), 2_000, null, 0);

        assertFalse(history.isEmpty());
        assertTrue(texts(history).stream().noneMatch(t -> t.startsWith(ContextDigest.PREFIX)),
            "没有摘要就不该凭空出现摘要行");
        assertTrue(history.stream().mapToInt(m -> m.text().length()).sum() <= 2_600,
            "丢旧之后应接近预算");
    }
}
