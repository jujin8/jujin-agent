package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 队列的落盘契约：**状态一变就落盘，恢复即暂停**。
 *
 * <p>为什么"取走也要落盘"值得单独钉：只落 offer 不落 poll，重启后已经跑过的消息
 * 会再跑一遍 —— 而重跑意味着又一次模型调用、又一次可能的副作用。
 */
class TurnQueuePersistenceTest {

    private static SessionKey key(String sid) { return SessionKey.of("local", sid); }

    /** 记录每次落盘快照，同时可以模拟"重启后读回来"。 */
    private static final class Recorder implements TurnQueue.Sink {
        final List<Snapshot> saved = new ArrayList<>();

        record Snapshot(String accountId, String sessionId, List<String> messages,
                        List<Boolean> hitl, boolean paused) { }

        @Override public void save(String accountId, String sessionId,
                                   List<TurnQueue.Item> items, boolean paused) {
            saved.add(new Snapshot(accountId, sessionId,
                items.stream().map(TurnQueue.Item::message).toList(),
                items.stream().map(TurnQueue.Item::hitl).toList(), paused));
        }

        Snapshot last() {
            return saved.get(saved.size() - 1);
        }
    }

    private static TurnQueue.Item item(String sid, String msg, boolean hitl) {
        return new TurnQueue.Item("local", sid, msg, hitl);
    }

    @Test
    void offerPersistsTheSnapshot() {
        var sink = new Recorder();
        var q = TurnQueue.withSink(sink);

        q.offer(item("s1", "A", false));
        q.offer(item("s1", "B", true));

        assertEquals(List.of("A", "B"), sink.last().messages());
        assertEquals(List.of(false, true), sink.last().hitl(), "hitl 必须跟着走");
        assertFalse(sink.last().paused());
    }

    @Test
    void pollPersistsToo() {
        var sink = new Recorder();
        var q = TurnQueue.withSink(sink);
        q.offer(item("s1", "A", false));
        q.offer(item("s1", "B", false));

        q.poll(key("s1"));

        assertEquals(List.of("B"), sink.last().messages(),
            "取走的那条必须从磁盘上消失，否则重启会重跑一遍");
    }

    @Test
    void drainLeavesNothingToRestore() {
        var sink = new Recorder();
        var q = TurnQueue.withSink(sink);
        q.offer(item("s1", "A", false));
        q.poll(key("s1"));

        assertTrue(sink.last().messages().isEmpty());
        assertFalse(sink.last().paused(), "没有待跑的就不该留暂停位");
    }

    /** 暂停与恢复都要落盘 —— 否则重启后"停着的队列"会自己跑起来。 */
    @Test
    void pauseAndResumePersist() {
        var sink = new Recorder();
        var q = TurnQueue.withSink(sink);
        q.offer(item("s1", "A", false));

        q.pause(key("s1"));
        assertTrue(sink.last().paused());

        q.resume(key("s1"));
        assertFalse(sink.last().paused());
    }

    /** 排队已经跑空之后再按停止：不留暂停位（否则会话列表永远显示"队列暂停"）。 */
    @Test
    void pausingADrainedQueueWritesNoPausedFlag() {
        var sink = new Recorder();
        var q = TurnQueue.withSink(sink);
        q.offer(item("s1", "A", false));
        q.poll(key("s1"));

        q.pause(key("s1"));

        assertTrue(sink.last().messages().isEmpty());
        assertFalse(sink.last().paused());
    }

    /** 恢复：顺序不变、一律暂停。 */
    @Test
    void restoreKeepsOrderAndForcesPause() {
        var q = TurnQueue.withSink(new Recorder());

        q.restore("local", "s1", List.of(
            new TurnQueue.Item("local", "s1", "旧的一", false),
            new TurnQueue.Item("local", "s1", "旧的二", false)), false);

        assertTrue(q.isPaused(key("s1")), "恢复必须暂停：重启中间隔了多久没人知道，不能自动开跑");
        assertEquals(2, q.size(key("s1")));
        assertNull(q.poll(key("s1")), "暂停状态下取不到队头");
        assertEquals(2, q.size(key("s1")), "取不到也不该把条目弄丢");
        q.resume(key("s1"));
        assertEquals("旧的一", q.poll(key("s1")).message());
        assertEquals("旧的二", q.poll(key("s1")).message());
    }

    /** 恢复后落盘的内容应该是"已暂停"，否则下次启动又会读回未暂停的快照。 */
    @Test
    void restorePersistsThePausedState() {
        var sink = new Recorder();
        var q = TurnQueue.withSink(sink);

        q.restore("local", "s1", List.of(item("s1", "A", false)), false);

        assertTrue(sink.last().paused());
        assertEquals(List.of("A"), sink.last().messages());
    }

    /** 超过上限的恢复条目要截断而不是撑爆队列。 */
    @Test
    void restoreRespectsTheCap() {
        var q = TurnQueue.withSink(null);
        var many = new ArrayList<TurnQueue.Item>();
        for (int i = 0; i < TurnQueue.MAX_PER_SESSION + 5; i++) {
            many.add(new TurnQueue.Item("local", "s1", "m" + i, false));
        }

        q.restore("local", "s1", many, true);
        assertEquals(TurnQueue.MAX_PER_SESSION, q.size(key("s1")));
    }

    /** 落盘失败必须回滚并报告，不能把未持久化的输入伪装成已接收。 */
    @Test
    void sinkFailureIsReportedAndRolledBack() {
        var q = TurnQueue.withSink((a, s, items, paused) -> {
            throw new IllegalStateException("磁盘满了");
        });

        assertThrows(IllegalStateException.class, () -> q.offer(item("s1", "A", false)));
        assertEquals(0, q.size(key("s1")), "落盘失败不得留下内存中的幽灵条目");
    }

    /** 不装配 Sink 时行为与从前完全一致（纯内存）。 */
    @Test
    void memoryOnlyQueueStillWorks() {
        var q = new TurnQueue();
        assertEquals(1, q.offer(item("s1", "A", false)));
        assertEquals("A", q.poll(key("s1")).message());
    }

    // ── 与真实存储串起来 ────────────────────────────────────

    @Test
    void recoveredFromDiskAfterRestart(@TempDir Path dir) {
        var store = new com.jujin.agent.session.SessionStore(new com.jujin.agent.session.InMemorySessionRepository());
        // 第一次"进程"：排两条
        var first = new TurnQueue(store);
        first.offer(item("s1", "还没跑的一", false));
        first.offer(item("s1", "还没跑的二", true));

        // "重启"：新的队列实例 + 启动恢复
        var second = new TurnQueue(store);
        var recovered = new QueueRecovery(store, second).recover();

        assertEquals(1, recovered, "应恢复 1 个会话");
        assertTrue(second.isPaused(key("s1")), "恢复即暂停");
        assertEquals(2, second.size(key("s1")));
        second.resume(key("s1"));
        assertEquals("还没跑的一", second.poll(key("s1")).message());
        assertTrue(second.poll(key("s1")).hitl(), "hitl 也要恢复");
    }
}
