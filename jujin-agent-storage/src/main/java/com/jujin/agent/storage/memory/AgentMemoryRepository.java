package com.jujin.agent.storage.memory;

import java.util.List;

/** 长期记忆的持久化端口 —— 业务规则留在 {@link AgentMemoryStore}。 */
public interface AgentMemoryRepository {

    List<AgentMemoryStore.Entry> load(String accountId);

    void save(String accountId, List<AgentMemoryStore.Entry> entries);
}
