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
        int[] pos = {-1};
        // 用 compute 把“取/建 deque + 修改 + 持久化”与 poll 的空队列摘除串行化，
        // 避免 offer 拿到刚被另一个线程从 map 摘掉的 deque，写入后条目丢失。
        queues.compute(key, (k, existing) -> {
            var q = existing != null ? existing : new ArrayDeque<TurnQueue.Item>();
            synchronized (q) {
                if (q.size() >= TurnQueue.MAX_PER_SESSION) return existing;
                q.addLast(item);
                try {
                    persistItems(key, q);
                } catch (RuntimeException e) {
                    q.removeLast();
                    throw e;
                }
                pos[0] = q.size();
                return q;
            }
        });
        return pos[0];
    }

    @Override
    public void offerFront(TurnQueue.Item item) {
        var key = SessionKey.of(item.accountId(), item.sessionId());
        queues.compute(key, (k, existing) -> {
            var q = existing != null ? existing : new ArrayDeque<TurnQueue.Item>();
            synchronized (q) {
                q.addFirst(item);
                try {
                    persistItems(key, q);
                } catch (RuntimeException e) {
                    q.removeFirst();
                    throw e;
                }
                return q;
            }
        });
    }

    @Override
    public void pause(SessionKey key) {
        if (key == null) return;
        boolean changed = paused.add(key);
        try {
            persistItems(key, queues.get(key));
        } catch (RuntimeException e) {
            if (changed) paused.remove(key);
            throw e;
        }
    }

    @Override
    public void resume(SessionKey key) {
        if (key == null) return;
        boolean wasPaused = paused.remove(key);
        try {
            persistItems(key, queues.get(key));
        } catch (RuntimeException e) {
            if (wasPaused) paused.add(key);
            throw e;
        }
    }

    @Override
    public boolean isPaused(SessionKey key) {
        return key != null && paused.contains(key);
    }

    @Override
    public TurnQueue.Item poll(SessionKey key) {
        if (key == null) return null;
        TurnQueue.Item[] head = {null};
        queues.computeIfPresent(key, (k, q) -> {
            synchronized (q) {
                if (isPaused(key)) return q;
                var h = q.pollFirst();
                if (h == null) return null;
                try {
                    persistItems(key, q);
                } catch (RuntimeException e) {
                    q.addFirst(h);
                    throw e;
                }
                head[0] = h;
                return q.isEmpty() ? null : q;
            }
        });
        return head[0];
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
        queues.compute(key, (k, existing) -> {
            var q = existing != null ? existing : new ArrayDeque<TurnQueue.Item>();
            synchronized (q) {
                var previous = List.copyOf(q);
                boolean wasPausedBefore = paused.contains(key);
                q.clear();
                if (items != null) {
                    for (var it : items) {
                        if (q.size() >= TurnQueue.MAX_PER_SESSION) break;
                        q.addLast(it);
                    }
                }
                paused.add(key);
                try {
                    persistItems(key, q);
                } catch (RuntimeException e) {
                    q.clear();
                    q.addAll(previous);
                    if (!wasPausedBefore) paused.remove(key);
                    throw e;
                }
                return q;
            }
        });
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
        Deque<TurnQueue.Item>[] previous = new Deque[1];
        boolean[] wasPaused = {false};
        try {
            queues.compute(key, (k, current) -> {
                previous[0] = current;
                wasPaused[0] = paused.remove(key);
                persistItems(key, null);   // 让 Sink 删掉 queue.json
                return null;
            });
        } catch (RuntimeException e) {
            if (previous[0] != null) queues.putIfAbsent(key, previous[0]);
            if (wasPaused[0]) paused.add(key);
            throw e;
        }
    }

    private void persistItems(SessionKey key, Deque<TurnQueue.Item> q) {
        if (sink == null || key == null) return;
        List<TurnQueue.Item> items;
        if (q == null) {
            items = List.of();
        } else {
            synchronized (q) { items = List.copyOf(q); }
        }
        try {
            sink.save(key.accountId(), key.sessionId(), items,
                !items.isEmpty() && paused.contains(key));
        } catch (RuntimeException e) {
            throw new IllegalStateException("队列持久化失败，操作未确认: " + key.storageKey(), e);
        }
    }
}
