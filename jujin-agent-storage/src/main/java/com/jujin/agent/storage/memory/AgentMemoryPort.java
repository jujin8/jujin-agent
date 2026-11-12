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

    List<AgentMemoryStore.Entry> rerankCandidates(String accountId, String query, int cap);

    String digest(String accountId, int maxEntries, int maxChars);

    String injectForPrompt(String accountId);

    AgentMemoryStore.Entry remember(String accountId, String kind, String text, String source);

    boolean forget(String accountId, String id);
}
