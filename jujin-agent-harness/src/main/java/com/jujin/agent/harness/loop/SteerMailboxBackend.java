package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.core.SteerNote;
import com.jujin.agent.runtime.session.SessionKey;

import java.util.List;

/** SteerMailbox 的存储后端：本地内存 / cloud 共享 Postgres。 */
public interface SteerMailboxBackend {

    SteerNote offer(SessionKey key, String text);

    List<SteerNote> drain(SessionKey key);

    int size(SessionKey key);

    void clear(SessionKey key);
}
