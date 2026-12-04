package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;

/** TurnQueue 的存储后端：本地内存 / cloud 共享 Postgres。 */
public interface TurnQueueBackend {

    int offer(TurnQueue.Item item);

    void offerFront(TurnQueue.Item item);

    void pause(SessionKey key);

    void resume(SessionKey key);

    boolean isPaused(SessionKey key);

    TurnQueue.Item poll(SessionKey key);

    int size(SessionKey key);

    void restore(String accountId, String sessionId, List<TurnQueue.Item> items, boolean wasPaused);

    List<TurnQueue.Item> peekAll(SessionKey key);

    /** 会话永久删除时清掉队列与 paused 状态。 */
    void clear(SessionKey key);
}
