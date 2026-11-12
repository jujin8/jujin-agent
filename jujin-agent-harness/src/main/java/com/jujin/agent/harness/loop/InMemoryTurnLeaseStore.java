package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 单进程运行态租约（local profile / 测试）。 */
public final class InMemoryTurnLeaseStore implements TurnLeaseStore {

    private final Map<SessionKey, Long> running = new ConcurrentHashMap<>();
    private final Set<SessionKey> cancels = ConcurrentHashMap.newKeySet();
    private final Set<SessionKey> stalls = ConcurrentHashMap.newKeySet();

    @Override
    public boolean tryStart(SessionKey key, long generation) {
        return key != null && running.putIfAbsent(key, generation) == null;
    }

    @Override public void heartbeat(SessionKey key, long generation) { }

    @Override
    public void finish(SessionKey key, long generation) {
        if (key != null) running.remove(key, generation);
    }

    @Override public boolean isRunning(SessionKey key) {
        return key != null && running.containsKey(key);
    }

    @Override public boolean cancel(SessionKey key) {
        return key != null && cancels.add(key);
    }

    @Override public boolean isCancelled(SessionKey key) {
        return key != null && cancels.contains(key);
    }

    @Override public void clearCancel(SessionKey key) {
        if (key != null) cancels.remove(key);
    }

    @Override public boolean markStall(SessionKey key) {
        return key != null && stalls.add(key);
    }

    @Override public void clearStall(SessionKey key) {
        if (key != null) stalls.remove(key);
    }

    @Override public int cancellingCount() {
        return cancels.size();
    }
}
