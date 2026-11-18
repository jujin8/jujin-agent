package com.jujin.agent.effects;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 单进程审批授权（local profile）。 */
public final class InMemoryApprovalGrantStore implements ApprovalGrantStore {

    /** 每个工具一个到期时间；local 重启即清空，TTL 只用于防止长期驻留。 */
    private final Map<SessionKey, Map<String, Long>> grants = new ConcurrentHashMap<>();

    @Override
    public void grant(SessionKey key, String toolName) {
        grant(key, toolName, Long.MAX_VALUE);
    }

    @Override
    public void grant(SessionKey key, String toolName, long ttlMs) {
        if (key == null || toolName == null || toolName.isBlank()) return;
        long expires = ttlMs <= 0 || ttlMs == Long.MAX_VALUE
            ? Long.MAX_VALUE : System.currentTimeMillis() + ttlMs;
        grants.computeIfAbsent(key, k -> new ConcurrentHashMap<>()).put(toolName, expires);
    }

    @Override
    public void revoke(SessionKey key, String toolName) {
        var set = grants.get(key);
        if (set == null || toolName == null) return;
        set.remove(toolName);
        if (set.isEmpty()) grants.remove(key);
    }

    @Override
    public boolean isGranted(SessionKey key, String toolName) {
        var set = grants.get(key);
        if (set == null || toolName == null) return false;
        Long expires = set.get(toolName);
        if (expires == null) return false;
        if (expires <= System.currentTimeMillis()) {
            set.remove(toolName);
            if (set.isEmpty()) grants.remove(key);
            return false;
        }
        return true;
    }

    @Override
    public List<String> granted(SessionKey key) {
        var set = grants.get(key);
        if (set == null) return List.of();
        long now = System.currentTimeMillis();
        set.entrySet().removeIf(e -> e.getValue() <= now);
        if (set.isEmpty()) {
            grants.remove(key);
            return List.of();
        }
        return set.keySet().stream().sorted().toList();
    }

    @Override
    public void clear(SessionKey key) {
        if (key != null) grants.remove(key);
    }

    @Override
    public int sessionCount() {
        long now = System.currentTimeMillis();
        grants.entrySet().removeIf(e -> {
            e.getValue().entrySet().removeIf(x -> x.getValue() <= now);
            return e.getValue().isEmpty();
        });
        return grants.size();
    }

    @Override
    public void purgeExpired(long now) {
        grants.entrySet().removeIf(e -> {
            e.getValue().entrySet().removeIf(x -> x.getValue() <= now);
            return e.getValue().isEmpty();
        });
    }
}
