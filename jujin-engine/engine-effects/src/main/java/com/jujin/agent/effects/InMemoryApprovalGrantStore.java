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
        grants.compute(key, (k, set) -> {
            var target = set == null ? new ConcurrentHashMap<String, Long>() : set;
            target.put(toolName, expires);
            return target;
        });
    }

    @Override
    public void revoke(SessionKey key, String toolName) {
        if (key == null || toolName == null) return;
        grants.computeIfPresent(key, (k, set) -> {
            set.remove(toolName);
            return set.isEmpty() ? null : set;
        });
    }

    @Override
    public boolean isGranted(SessionKey key, String toolName) {
        if (key == null || toolName == null) return false;
        long now = System.currentTimeMillis();
        boolean[] allowed = {false};
        grants.computeIfPresent(key, (k, set) -> {
            Long expires = set.get(toolName);
            if (expires == null) return set;
            if (expires > now) {
                allowed[0] = true;
                return set;
            }
            set.remove(toolName);
            return set.isEmpty() ? null : set;
        });
        return allowed[0];
    }

    @Override
    public List<String> granted(SessionKey key) {
        if (key == null) return List.of();
        long now = System.currentTimeMillis();
        List<String>[] out = new List[]{List.of()};
        grants.computeIfPresent(key, (k, set) -> {
            set.entrySet().removeIf(e -> e.getValue() <= now);
            if (set.isEmpty()) return null;
            out[0] = set.keySet().stream().sorted().toList();
            return set;
        });
        return out[0];
    }

    @Override
    public void clear(SessionKey key) {
        if (key != null) grants.remove(key);
    }

    @Override
    public int sessionCount() {
        purgeExpired(System.currentTimeMillis());
        return grants.size();
    }

    @Override
    public void purgeExpired(long now) {
        for (SessionKey key : List.copyOf(grants.keySet())) {
            grants.computeIfPresent(key, (k, set) -> {
                set.entrySet().removeIf(e -> e.getValue() <= now);
                return set.isEmpty() ? null : set;
            });
        }
    }
}
