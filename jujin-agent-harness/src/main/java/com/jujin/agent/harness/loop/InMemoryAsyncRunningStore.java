package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.session.SessionKey;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 单进程异步运行登记（local profile / 测试）。 */
public final class InMemoryAsyncRunningStore implements AsyncRunningStore {

    private final Set<SessionKey> running = ConcurrentHashMap.newKeySet();

    @Override public boolean add(SessionKey key) {
        return key != null && running.add(key);
    }

    @Override public void remove(SessionKey key) {
        if (key != null) running.remove(key);
    }

    @Override public boolean contains(SessionKey key) {
        return key != null && running.contains(key);
    }

    @Override public boolean touch(SessionKey key) {
        return key != null && running.contains(key);
    }

    @Override public int count() {
        return running.size();
    }
}
