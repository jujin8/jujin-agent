package com.jujin.agent.storage.memory;

import java.util.List;

/** 长期记忆的持久化端口 —— 业务规则留在 {@link AgentMemoryStore}。 */
public interface AgentMemoryRepository {

    record Versioned(List<AgentMemoryStore.Entry> entries, long version) {
    }

    List<AgentMemoryStore.Entry> load(String accountId);

    void save(String accountId, List<AgentMemoryStore.Entry> entries);

    /** 带版本读取；local 文件实现版本恒为 0。 */
    default Versioned loadVersioned(String accountId) {
        return new Versioned(load(accountId), 0);
    }

    /** 乐观锁写入；local 默认忽略 expectedVersion。 */
    default long save(String accountId, List<AgentMemoryStore.Entry> entries, long expectedVersion) {
        save(accountId, entries);
        return expectedVersion + 1;
    }
}
