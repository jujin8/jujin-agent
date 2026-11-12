package com.jujin.agent.effects;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 单进程审批授权（local profile）。 */
public final class InMemoryApprovalGrantStore implements ApprovalGrantStore {

    private final Map<SessionKey, Set<String>> grants = new ConcurrentHashMap<>();

    @Override
    public void grant(SessionKey key, String toolName) {
        if (key == null || toolName == null || toolName.isBlank()) return;
        grants.computeIfAbsent(key, k -> ConcurrentHashMap.newKeySet()).add(toolName);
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
        return set != null && set.contains(toolName);
    }

    @Override
    public List<String> granted(SessionKey key) {
        var set = grants.get(key);
        return set == null ? List.of() : set.stream().sorted().toList();
    }

    @Override
    public void clear(SessionKey key) {
        if (key != null) grants.remove(key);
    }

    @Override
    public int sessionCount() {
        return grants.size();
    }
}
