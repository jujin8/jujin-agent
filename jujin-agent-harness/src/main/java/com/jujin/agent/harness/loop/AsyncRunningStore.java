package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;

/** AsyncTurns 的跨副本“正在跑”登记：本地内存 / cloud Postgres。 */
public interface AsyncRunningStore {

    boolean add(SessionKey key);

    void remove(SessionKey key);

    boolean contains(SessionKey key);

    int count();
}
