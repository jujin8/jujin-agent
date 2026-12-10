package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;

import java.time.Instant;
import java.util.List;

/** Raw persistence port for session event streams, metadata and queued input. */
public interface SessionRepository {

    record StoredMeta(boolean visible, Instant updatedAt) {}

    /**
     * 列表页需要的轻量摘要。
     *
     * <p>不能为了列会话列表把每条事件都 JSON 解析一遍；实现可以只扫类型行/文件 mtime，
     * 但必须返回精确的事件条数和最后一个 `turn_state`。
     */
    record Summary(int eventCount, Instant updatedAt, SessionStore.TurnState turnState,
                   long lastTurnStateAt, boolean hasRewind) {
        public static Summary empty() {
            return new Summary(0, Instant.EPOCH, SessionStore.TurnState.IDLE, -1, false);
        }
    }

    /**
     * 默认实现从完整事件流计算；本地文件实现应覆写为轻量扫描。
     */
    default Summary summary(String accountId, String sessionId) {
        var events = loadEvents(accountId, sessionId);
        if (events.isEmpty()) return Summary.empty();
        SessionStore.TurnState state = SessionStore.TurnState.IDLE;
        long stateAt = -1;
        boolean rewind = false;
        Instant updated = Instant.EPOCH;
        for (var e : events) {
            if (e == null) continue;
            if (e.at() > updated.toEpochMilli()) updated = Instant.ofEpochMilli(e.at());
            if ("message_rewind".equals(e.type())) rewind = true;
            if ("turn_state".equals(e.type()) && e.data() != null) {
                Object v = e.data().get("state");
                if (v != null) {
                    try {
                        state = SessionStore.TurnState.valueOf(
                            String.valueOf(v).toUpperCase(java.util.Locale.ROOT));
                        stateAt = e.at();
                    } catch (IllegalArgumentException ignored) {
                        // 协议扩容容错：未知状态不作为最后一个已知状态
                    }
                }
            }
        }
        return new Summary(events.size(), updated, state, stateAt, rewind);
    }

    boolean eventsExist(String accountId, String sessionId);

    List<EventProtocol.Envelope> loadEvents(String accountId, String sessionId);

    /**
     * 追加一条事件。
     *
     * @return true = 事件已持久化（新写入或此前已存在）；false = 本次没有写成功。
     *         调用方不能用“文件存在”推断这次写入成功。
     */
    boolean appendEvent(String accountId, String sessionId, EventProtocol.Envelope event);

    long eventsSize(String accountId, String sessionId);

    boolean replaceEvents(String accountId, String sessionId, List<EventProtocol.Envelope> events);

    List<String> sessionIds(String accountId);

    /** Null means no stored meta file; the caller applies defaults. */
    StoredMeta loadMeta(String accountId, String sessionId);

    void saveMeta(String accountId, String sessionId, StoredMeta meta);

    boolean deleteSession(String accountId, String sessionId);

    void saveQueue(String accountId, String sessionId, SessionStore.SavedQueue queue);

    SessionStore.SavedQueue loadQueue(String accountId, String sessionId);

    List<SessionKey> sessionsWithQueues();
}
