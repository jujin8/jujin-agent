package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 会话事件存储端口 —— 本地实现是 JSONL，云端实现可以是 Postgres/事件流。
 *
 * <p>值类型暂时复用 {@link SessionStore} 的嵌套 record：它们就是协议形状
 * （事件信封 / 三态 / 队列），换存储实现不需要换形状。端口只负责持久化，
 * seq 分配、三态派生、队列语义仍由本地实现保证并在端口测试中钉住。
 *
 * <p><b>没有“当前账户”重载</b>：accountId 必须由调用方显式传入。
 */
public interface SessionStorePort {

    boolean exists(String accountId, String sessionId);

    boolean visible(String accountId, String sessionId);

    boolean live(String accountId, String sessionId, long staleAfterMs);

    void heartbeat(String accountId, String sessionId);

    void markDead(String accountId, String sessionId);

    long idleMs(String accountId, String sessionId, long now);

    long awaitingSinceMs(String accountId, String sessionId);

    SessionStore.TurnState turnState(String accountId, String sessionId);

    SessionStore.State state(String accountId, String sessionId, long staleAfterMs);

    long currentSeq(String accountId, String sessionId);

    long nextSeq(String accountId, String sessionId);

    /**
     * 追加一条事件。
     *
     * @return true = 事件已持久化；false = 没有写成功（重复 seq 或底层失败）。
     *         不能用 {@link #exists} 推断本次 append 成功。
     */
    boolean append(String accountId, String sessionId, EventProtocol.Envelope envelope);

    /**
     * 分配 seq、构造事件、落盘、广播 —— **在同一临界区**完成。
     *
     * <p>为什么不能拆成 {@code nextSeq()} + {@code append()}：并发写时
     * A 拿到 100、B 拿到 101，B 先落盘/广播，客户端会先看到 101 再看到 100；
     * 断线按 101 续传就会永久漏掉 100。本地实现覆写为同步原子操作；
     * 云端实现可继承默认实现（跨副本仍需更细的租约/排序）。
     *
     * @param build     用分配到的 seq 构造事件
     * @param broadcast 落盘后的广播（可为 null）
     */
    default EventProtocol.Envelope appendNext(String accountId, String sessionId,
            Function<Long, EventProtocol.Envelope> build, Consumer<EventProtocol.Envelope> broadcast) {
        var envelope = build.apply(nextSeq(accountId, sessionId));
        if (!append(accountId, sessionId, envelope)) {
            throw new IllegalStateException("会话事件落盘失败：session=" + sessionId
                + " seq=" + envelope.seq());
        }
        if (broadcast != null) broadcast.accept(envelope);
        return envelope;
    }

    boolean compactIfNeeded(String accountId, String sessionId);

    List<EventProtocol.Envelope> events(String accountId, String sessionId);

    /**
     * 某个 seq 之后的**可见**事件（SSE 回放/断线续传）。
     *
     * <p>必须应用 rewind 投影；否则 `/rewind` 后的新连接会把被隐藏的消息重新推给客户端。
     */
    List<EventProtocol.Envelope> eventsAfter(String accountId, String sessionId, long after);

    /**
     * rewind 之后的可见事件流（原始事件 + 最新标记的只读投影）。
     *
     * <p>默认实现对本地/cloud 都成立；需要优化时可覆写。
     */
    default List<EventProtocol.Envelope> visibleEvents(String accountId, String sessionId) {
        return SessionRewind.visible(events(accountId, sessionId));
    }

    List<SessionStore.Meta> sessions(String accountId);

    List<SessionStore.Message> messages(String accountId, String sessionId);

    void setVisible(String accountId, String sessionId, boolean visible);

    /**
     * 永久删除一个会话的存储（事件、元数据、队列；本地/cloud 各自实现）。
     *
     * <p>这是**不可恢复**操作；调用方必须先校验“已归档、无运行、无排队”，
     * 并向用户做显式确认。返回 false 表示目标本来就不存在。
     */
    boolean purge(String accountId, String sessionId);

    void saveQueue(String accountId, String sessionId, SessionStore.SavedQueue queue);

    SessionStore.SavedQueue loadQueue(String accountId, String sessionId);

    List<SessionStore.PendingQueue> pendingQueues();
}
