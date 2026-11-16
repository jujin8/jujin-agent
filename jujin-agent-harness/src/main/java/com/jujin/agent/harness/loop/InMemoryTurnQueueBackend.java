package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 进程内队列（local profile）；落盘仍由 Sink 负责。 */
public final class InMemoryTurnQueueBackend implements TurnQueueBackend {

    private final Map<SessionKey, Deque<TurnQueue.Item>> queues = new ConcurrentHashMap<>();
    private final Set<SessionKey> paused = ConcurrentHashMap.newKeySet();
    private final TurnQueue.Sink sink;

    public InMemoryTurnQueueBackend(TurnQueue.Sink sink) {
        this.sink = sink;
    }

    @Override
    public int offer(TurnQueue.Item item) {
        var key = SessionKey.of(item.accountId(), item.sessionId());
        var q = queues.computeIfAbsent(key, k -> new ArrayDeque<>());
        int pos;
        synchronized (q) {
            if (q.size() >= TurnQueue.MAX_PER_SESSION) return -1;
            q.addLast(item);
            pos = q.size();
        }
        persist(key);
        return pos;
    }

    @Override
    public void offerFront(TurnQueue.Item item) {
        var key = SessionKey.of(item.accountId(), item.sessionId());
        var q = queues.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) { q.addFirst(item); }
        persist(key);
    }

    @Override
    public void pause(SessionKey key) {
        if (key == null) return;
        paused.add(key);
        persist(key);
    }

    @Override
    public void resume(SessionKey key) {
        if (key == null) return;
        paused.remove(key);
        persist(key);
    }

    @Override
    public boolean isPaused(SessionKey key) {
        return key != null && paused.contains(key);
    }

    @Override
    public TurnQueue.Item poll(SessionKey key) {
        if (key == null || isPaused(key)) return null;
        var q = queues.get(key);
        if (q == null) return null;
        TurnQueue.Item head;
        synchronized (q) { head = q.pollFirst(); }
        if (head != null) persist(key);
        return head;
    }

    @Override
    public int size(SessionKey key) {
        var q = key == null ? null : queues.get(key);
        if (q == null) return 0;
        synchronized (q) { return q.size(); }
    }

    @Override
    public void restore(String accountId, String sessionId, List<TurnQueue.Item> items, boolean wasPaused) {
        if (accountId == null || sessionId == null) return;
        var key = SessionKey.of(accountId, sessionId);
        var q = queues.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (q) {
            q.clear();
            for (var it : items) {
                if (q.size() >= TurnQueue.MAX_PER_SESSION) break;
                q.addLast(it);
            }
        }
        paused.add(key);
        persist(key);
    }

    @Override
    public List<TurnQueue.Item> peekAll(SessionKey key) {
        var q = key == null ? null : queues.get(key);
        if (q == null) return List.of();
        synchronized (q) { return List.copyOf(q); }
    }

    @Override
    public void clear(SessionKey key) {
        if (key == null) return;
        queues.remove(key);
        paused.remove(key);
        persist(key);   // 让 Sink 删掉 queue.json
    }

    private void persist(SessionKey key) {
        if (sink == null || key == null) return;
        var q = queues.get(key);
        List<TurnQueue.Item> items;
        if (q == null) {
            items = List.of();
        } else {
            synchronized (q) { items = List.copyOf(q); }
        }
        try {
            sink.save(key.accountId(), key.sessionId(), items, !items.isEmpty() && isPaused(key));
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(InMemoryTurnQueueBackend.class)
                .warn("队列落盘失败 session={}: {}", key.storageKey(), e.getMessage());
        }
    }
}
