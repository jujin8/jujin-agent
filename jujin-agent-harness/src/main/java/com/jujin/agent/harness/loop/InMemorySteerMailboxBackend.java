package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.session.SessionKey;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** 进程内插话邮箱（local profile）。 */
public final class InMemorySteerMailboxBackend implements SteerMailboxBackend {

    private final Map<SessionKey, Deque<SteerNote>> boxes = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();

    @Override
    public SteerNote offer(SessionKey key, String text) {
        if (key == null || text == null || text.isBlank()) return null;
        String clipped = text.length() > SteerMailbox.MAX_TEXT_CHARS
            ? text.substring(0, SteerMailbox.MAX_TEXT_CHARS) : text;
        var note = new SteerNote("st-" + seq.incrementAndGet(), clipped);
        var box = boxes.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (box) {
            if (box.size() >= SteerMailbox.MAX_PER_SESSION) return null;
            box.addLast(note);
        }
        return note;
    }

    @Override
    public List<SteerNote> drain(SessionKey key) {
        var box = key == null ? null : boxes.get(key);
        if (box == null) return List.of();
        synchronized (box) {
            if (box.isEmpty()) return List.of();
            var out = List.copyOf(box);
            box.clear();
            return out;
        }
    }

    @Override
    public int size(SessionKey key) {
        var box = key == null ? null : boxes.get(key);
        if (box == null) return 0;
        synchronized (box) { return box.size(); }
    }

    @Override
    public void clear(SessionKey key) {
        if (key != null) boxes.remove(key);
    }
}
