package com.jujin.agent.runtime.session;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SessionKeyTest {

    @Test
    void includesAccountAndSessionInStorageKey() {
        var key = new SessionKey("acc-a", "main");
        assertEquals("acc-a|main", key.storageKey());
        assertEquals(key, SessionKey.of("acc-a", "main"));
        assertNotEquals(key, SessionKey.of("acc-b", "main"),
            "同 sessionId 不同账户必须是不同 key");
    }

    @Test
    void rejectsBlankAndAmbiguousParts() {
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("a", " "));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("a|x", "s"));
        assertThrows(IllegalArgumentException.class, () -> new SessionKey("a", "s|x"));
    }
}
