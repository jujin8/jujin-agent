package com.jujin.agent.local.adapters.session;

import com.jujin.agent.session.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 排队输入的落盘与恢复。
 *
 * <p>这条数据不稀缺也不值钱，但它**是别人说出口的话** —— 丢了用户只会觉得"我发了但没反应"。
 * 所以这里钉的是：写进去能读回来、顺序不变、空队列不留垃圾、坏文件不能拖垮启动。
 */
class SessionQueueTest {

    private static final String ACC = "local";
    private static final String SID = "s1";

    private static SessionStore.QueuedItem item(String text, boolean hitl) {
        return new SessionStore.QueuedItem(text, hitl, 1_700_000_000_000L);
    }

    private static Path queueFile(Path dir, String acc, String sid) {
        return dir.resolve("accounts").resolve(acc).resolve("sessions").resolve(sid)
            .resolve("queue.json");
    }

    @Test
    void savedQueueReadsBackInOrder(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.saveQueue(ACC, SID, new SessionStore.SavedQueue(
            List.of(item("第一句", false), item("第二句", true)), true));

        var back = store.loadQueue(ACC, SID);
        assertEquals(List.of("第一句", "第二句"),
            back.items().stream().map(SessionStore.QueuedItem::message).toList(),
            "顺序就是语义 —— 恢复后打乱等于替用户重排了对话");
        assertTrue(back.paused());
        assertTrue(back.items().get(1).hitl(), "hitl 要跟着回放（会不会问审批取决于它）");
        assertEquals(1_700_000_000_000L, back.items().get(0).at());
    }

    /** 空快照不留文件：否则启动扫描会把所有历史会话都读一遍。 */
    @Test
    void emptySnapshotRemovesTheFile(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.saveQueue(ACC, SID, new SessionStore.SavedQueue(List.of(item("x", false)), false));
        assertTrue(Files.isRegularFile(queueFile(dir, ACC, SID)));

        store.saveQueue(ACC, SID, SessionStore.SavedQueue.EMPTY);
        assertFalse(Files.isRegularFile(queueFile(dir, ACC, SID)), "空队列应删除文件");
        assertTrue(store.loadQueue(ACC, SID).items().isEmpty());
    }

    /** 启动扫描只交出"真的还有东西"的会话。 */
    @Test
    void pendingQueuesFindsOnlySessionsWithInput(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.saveQueue(ACC, "has-queue", new SessionStore.SavedQueue(
            List.of(item("等着", false)), true));
        store.saveQueue(ACC, "empty", SessionStore.SavedQueue.EMPTY);

        var pending = store.pendingQueues();
        assertEquals(1, pending.size(), pending.toString());
        assertEquals("has-queue", pending.get(0).sessionId());
        assertEquals(ACC, pending.get(0).accountId());
        assertEquals(1, pending.get(0).queue().items().size());
    }

    /** 跨账户：排队输入不该因为某个账户不在当前配置里就被丢掉。 */
    @Test
    void pendingQueuesSpansAccounts(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        store.saveQueue("local", "a", new SessionStore.SavedQueue(List.of(item("甲", false)), true));
        store.saveQueue("work", "b", new SessionStore.SavedQueue(List.of(item("乙", false)), true));

        var ids = store.pendingQueues().stream()
            .map(p -> p.accountId() + "/" + p.sessionId()).sorted().toList();
        assertEquals(List.of("local/a", "work/b"), ids);
    }

    /** 坏文件按空队列处理：队列可丢，服务不可停。 */
    @Test
    void corruptFileYieldsEmptyInsteadOfThrowing(@TempDir Path dir) throws Exception {
        var file = queueFile(dir, ACC, SID);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{ 这不是 json");

        var store = new SessionStore(new FileSessionRepository(dir));
        var q = assertDoesNotThrow(() -> store.loadQueue(ACC, SID));
        assertTrue(q.items().isEmpty());
        assertEquals(0, store.pendingQueues().size());
    }

    /** 落盘失败必须显式失败：否则上游会回滚内存队列并报错，而不是假装“已排队”。 */
    @Test
    void saveFailurePropagatesInsteadOfSilentlySucceeding(@TempDir Path dir) throws Exception {
        var repo = new FileSessionRepository(dir);
        Path sessions = dir.resolve("accounts").resolve(ACC).resolve("sessions");
        Files.createDirectories(sessions);
        // 把会话目录位置占成普通文件，queue.json 的父目录无法创建。
        Files.writeString(sessions.resolve("blocked"), "not a directory");

        var error = assertThrows(RuntimeException.class, () -> repo.saveQueue(ACC, "blocked",
            new SessionStore.SavedQueue(List.of(item("x", false)), false)));
        assertTrue(error.getMessage().contains("队列落盘失败"), error.getMessage());
    }

    /** 没有队列文件的会话是常态，不该报错也不该建目录。 */
    @Test
    void missingFileIsJustEmpty(@TempDir Path dir) {
        var store = new SessionStore(new FileSessionRepository(dir));
        assertTrue(store.loadQueue(ACC, "never-used").items().isEmpty());
        assertFalse(Files.exists(queueFile(dir, ACC, "never-used")));
    }
}
