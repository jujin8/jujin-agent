package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;
import com.jujin.agent.runtime.session.SessionKey;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Process-local default for embedded hosts and tests without durable session storage. */
public final class InMemorySessionRepository implements SessionRepository {

    private static final Map<String, Data> SHARED = new ConcurrentHashMap<>();

    private final Data data;

    /** Isolated instance for embedded use/tests that do not need reopen semantics. */
    public InMemorySessionRepository() {
        this.data = new Data();
    }

    /** Reopenable instance: same namespace shares state across instances in this process. */
    public InMemorySessionRepository(String namespace) {
        this.data = SHARED.computeIfAbsent(namespace, ignored -> new Data());
    }

    private static final class Data {
        private final Map<String, List<EventProtocol.Envelope>> events = new ConcurrentHashMap<>();
        private final Map<String, StoredMeta> metas = new ConcurrentHashMap<>();
        private final Map<String, SessionStore.SavedQueue> queues = new ConcurrentHashMap<>();
    }

    private static String key(String accountId, String sessionId) {
        return accountId + "\u0000" + sessionId;
    }

    @Override public boolean eventsExist(String accountId, String sessionId) {
        return data.events.containsKey(key(accountId, sessionId));
    }

    @Override public List<EventProtocol.Envelope> loadEvents(String accountId, String sessionId) {
        return List.copyOf(data.events.getOrDefault(key(accountId, sessionId), List.of()));
    }

    @Override public synchronized boolean appendEvent(String accountId, String sessionId,
                                                      EventProtocol.Envelope event) {
        var old = data.events.getOrDefault(key(accountId, sessionId), List.of());
        var next = new ArrayList<>(old);
        next.add(event);
        data.events.put(key(accountId, sessionId), List.copyOf(next));
        return true;
    }

    @Override public long eventsSize(String accountId, String sessionId) {
        return loadEvents(accountId, sessionId).stream()
            .mapToLong(e -> com.jujin.freeway.commons.json.JsonUtils.toJson(e.toMap()).length())
            .sum();
    }

    @Override public synchronized boolean replaceEvents(String accountId, String sessionId,
                                                        List<EventProtocol.Envelope> replacement) {
        data.events.put(key(accountId, sessionId), List.copyOf(replacement));
        return true;
    }

    @Override public List<String> sessionIds(String accountId) {
        String prefix = accountId + "\u0000";
        return data.events.keySet().stream()
            .filter(k -> k.startsWith(prefix))
            .map(k -> k.substring(prefix.length()))
            .toList();
    }

    @Override public StoredMeta loadMeta(String accountId, String sessionId) {
        return data.metas.get(key(accountId, sessionId));
    }

    @Override public void saveMeta(String accountId, String sessionId, StoredMeta meta) {
        data.metas.put(key(accountId, sessionId), meta);
    }

    @Override public synchronized boolean deleteSession(String accountId, String sessionId) {
        String k = key(accountId, sessionId);
        boolean removed = data.events.remove(k) != null | data.metas.remove(k) != null | data.queues.remove(k) != null;
        return removed;
    }

    @Override public void saveQueue(String accountId, String sessionId, SessionStore.SavedQueue queue) {
        String k = key(accountId, sessionId);
        if (queue == null || queue.empty()) data.queues.remove(k);
        else data.queues.put(k, queue);
    }

    @Override public SessionStore.SavedQueue loadQueue(String accountId, String sessionId) {
        return data.queues.getOrDefault(key(accountId, sessionId), SessionStore.SavedQueue.EMPTY);
    }

    @Override public List<SessionKey> sessionsWithQueues() {
        return data.queues.keySet().stream()
            .filter(k -> !data.queues.get(k).empty())
            .map(k -> {
                int sep = k.indexOf('\u0000');
                return SessionKey.of(k.substring(0, sep), k.substring(sep + 1));
            })
            .toList();
    }
}
