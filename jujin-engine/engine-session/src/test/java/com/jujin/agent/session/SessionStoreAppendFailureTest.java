package com.jujin.agent.session;

import com.jujin.agent.runtime.event.EventProtocol;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** 落盘失败不能让内存/广播把这条事件当成已经存在。 */
class SessionStoreAppendFailureTest {

    private static final String ACC = "local";
    private static final String SID = "s-fail";

    private static EventProtocol.Envelope env(long seq) {
        return new EventProtocol.Envelope(EventProtocol.VERSION, seq, "message",
            1_700_000_000_000L + seq, Map.of("role", "user", "text", "x"));
    }

    /** 只实现 append/load 的最小 repository；其它方法返回空默认值。 */
    private static SessionRepository repository(AtomicBoolean fail, List<Long> written) {
        return (SessionRepository) Proxy.newProxyInstance(
            SessionRepository.class.getClassLoader(),
            new Class<?>[]{SessionRepository.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "eventsExist" -> !written.isEmpty();
                case "appendEvent" -> {
                    if (fail.get()) yield false;
                    var e = (EventProtocol.Envelope) args[2];
                    written.add(e.seq());
                    yield true;
                }
                case "loadEvents" -> List.of();
                case "loadMeta", "loadQueue" -> null;
                case "deleteSession" -> false;
                case "eventsSize" -> 0L;
                case "sessionIds", "sessionsWithQueues" -> List.of();
                case "replaceEvents" -> true;
                case "toString" -> "FailingSessionRepository";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> defaultValue(method.getReturnType());
            });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == long.class) return 0L;
        if (type == int.class) return 0;
        return null;
    }

    @Test
    void failedWriteDoesNotMarkSeqSeenOrBroadcast() {
        var fail = new AtomicBoolean(true);
        var written = new ArrayList<Long>();
        var store = new SessionStore(repository(fail, written));
        var broadcast = new AtomicBoolean();

        assertFalse(store.append(ACC, SID, env(1)), "写失败必须显式返回 false");
        assertFalse(broadcast.get());
        assertTrue(written.isEmpty());

        fail.set(false);
        assertTrue(store.append(ACC, SID, env(1)),
            "同一 seq 在失败后必须还能重试，不能被 seen 永久挡住");
        assertEquals(List.of(1L), written);
    }

    @Test
    void appendNextDoesNotBroadcastFailedEvent() {
        var fail = new AtomicBoolean(true);
        var written = new ArrayList<Long>();
        var store = new SessionStore(repository(fail, written));
        var broadcast = new ArrayList<Long>();

        assertThrows(IllegalStateException.class, () -> store.appendNext(ACC, SID,
            s -> env(s), e -> broadcast.add(e.seq())));
        assertTrue(broadcast.isEmpty(), "未落盘事件不能广播");

        fail.set(false);
        store.appendNext(ACC, SID, s -> env(s), e -> broadcast.add(e.seq()));
        assertEquals(1, written.size());
        assertEquals(written, new ArrayList<>(broadcast),
            "成功写入的 seq 才允许广播");
    }
}
