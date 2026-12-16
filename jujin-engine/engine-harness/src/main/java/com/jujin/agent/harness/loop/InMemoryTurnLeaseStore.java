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
        if (key == null) return false;
        if (running.putIfAbsent(key, generation) != null) return false;
        // 新 lease 开始：清掉上一轮遗留的 Stop/stall，避免旧标记误杀新轮。
        cancels.remove(key);
        stalls.remove(key);
        return true;
    }

    @Override
    public boolean isOwner(SessionKey key, long generation) {
        return key != null && Long.valueOf(generation).equals(running.get(key));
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

    @Override
    public void clearCancel(SessionKey key, long generation) {
        if (key == null) return;
        Long current = running.get(key);
        // 新轮已用不同 generation 持有租约时，旧轮的迟到收尾不能清掉它的取消标记。
        if (current == null || current == generation) cancels.remove(key);
    }

    @Override public boolean markStall(SessionKey key) {
        return key != null && stalls.add(key);
    }

    @Override
    public boolean markStall(SessionKey key, long generation) {
        if (key == null) return false;
        Long current = running.get(key);
        // 旧 generation 的迟到心跳不能给新租约打标记；租约已释放也不留残留标记。
        if (current == null || current != generation) return false;
        return stalls.add(key);
    }

    @Override public void clearStall(SessionKey key) {
        if (key != null) stalls.remove(key);
    }

    @Override
    public void clearStall(SessionKey key, long generation) {
        if (key == null) return;
        Long current = running.get(key);
        if (current == null || current == generation) stalls.remove(key);
    }

    @Override public int cancellingCount() {
        return cancels.size();
    }
}
