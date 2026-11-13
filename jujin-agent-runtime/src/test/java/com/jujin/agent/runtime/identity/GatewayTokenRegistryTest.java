package com.jujin.agent.runtime.identity;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

class GatewayTokenRegistryTest {

    @AfterEach
    void cleanup() {
        GatewayTokenRegistry.clearAll();
    }

    @Test
    void fetchesAndCachesWhenNoRequestContext() {
        AtomicReference<String> source = new AtomicReference<>();
        GatewayTokenRegistry.installFetcher((account, src) -> {
            source.set(src);
            return new GatewayTokenRegistry.Token("gw-" + account, 60);
        });

        AtomicReference<String> bound = new AtomicReference<>();
        GatewayTokenRegistry.call("acc-1", "schedule",
            () -> {
                bound.set(GatewayTokenContext.current());
                return null;
            });

        assertEquals("gw-acc-1", bound.get());
        assertEquals("schedule", source.get());
        // 第二次命中缓存，不再调用 fetcher
        assertEquals("gw-acc-1", GatewayTokenRegistry.getOrFetch("acc-1", "schedule"));
    }

    @Test
    void keepsSourcesIsolated() {
        GatewayTokenRegistry.put("acc-2", "chat", "chat-token", 60);
        GatewayTokenRegistry.put("acc-2", "schedule", "schedule-token", 60);
        assertEquals("chat-token", GatewayTokenRegistry.get("acc-2", "chat"));
        assertEquals("schedule-token", GatewayTokenRegistry.get("acc-2", "schedule"));
        assertEquals("", GatewayTokenRegistry.get("acc-2", "diagnosis"));
    }

}
