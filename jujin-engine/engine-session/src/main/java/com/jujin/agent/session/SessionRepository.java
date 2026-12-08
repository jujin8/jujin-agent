package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;

import java.time.Instant;
import java.util.List;

/** Raw persistence port for session event streams, metadata and queued input. */
public interface SessionRepository {

    record StoredMeta(boolean visible, Instant updatedAt) {}

    boolean eventsExist(String accountId, String sessionId);

    List<EventProtocol.Envelope> loadEvents(String accountId, String sessionId);

    void appendEvent(String accountId, String sessionId, EventProtocol.Envelope event);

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
