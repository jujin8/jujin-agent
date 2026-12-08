package com.jujin.agent.storage.memory;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Process-local repository for tests and embedded deployments without durable storage. */
public final class InMemoryAgentMemoryRepository implements AgentMemoryRepository {

    private final ConcurrentHashMap<String, List<AgentMemoryStore.Entry>> byAccount =
        new ConcurrentHashMap<>();

    @Override public List<AgentMemoryStore.Entry> load(String accountId) {
        return List.copyOf(byAccount.getOrDefault(accountId, List.of()));
    }

    @Override public void save(String accountId, List<AgentMemoryStore.Entry> entries) {
        byAccount.put(accountId, List.copyOf(entries));
    }
}
