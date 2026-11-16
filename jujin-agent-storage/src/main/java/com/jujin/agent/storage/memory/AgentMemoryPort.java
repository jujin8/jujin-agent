package com.jujin.agent.storage.memory;

import java.util.List;

/**
 * 长期记忆存储端口 —— 本地实现是账户目录下的 JSON，云端实现可以是共享表/向量库。
 *
 * <p>语义仍由本地实现负责（注入策略、近义合并、条数上限）；端口只暴露消费者需要的
 * 读写操作，所有方法显式带 accountId。
 */
public interface AgentMemoryPort {

    int count(String accountId);

    boolean isEmpty(String accountId);

    List<AgentMemoryStore.Entry> search(String accountId, String query, int limit);

    /** 带 scope/symbol 过滤；旧实现默认退化为全量检索。 */
    default List<AgentMemoryStore.Entry> search(String accountId, String query, int limit,
                                                 MemoryEntryScope scope, String symbol) {
        return search(accountId, query, limit);
    }

    List<AgentMemoryStore.Entry> rerankCandidates(String accountId, String query, int cap);

    String digest(String accountId, int maxEntries, int maxChars);

    String injectForPrompt(String accountId);

    /** 只读索引（一行摘要 + id）；默认回退到全文注入，旧实现无需改。 */
    default String injectIndexForPrompt(String accountId) {
        return injectForPrompt(accountId);
    }

    /** 按 id 取一条；默认空（旧实现/测试桩）。 */
    default java.util.Optional<AgentMemoryStore.Entry> find(String accountId, String id) {
        return java.util.Optional.empty();
    }

    AgentMemoryStore.Entry remember(String accountId, String kind, String text, String source);

    /** 带 scope/来源时效的写入；旧实现默认退化为账户级。 */
    default AgentMemoryStore.Entry remember(String accountId, String kind, String text,
                                             String source, MemoryEntryScope scope,
                                             String symbol, String observedAt, String expiresAt) {
        return remember(accountId, kind, text, source);
    }

    boolean forget(String accountId, String id);
}
