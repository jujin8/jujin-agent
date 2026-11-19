package com.jujin.agent.runtime.identity;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 线程上的账户归属必须**有界且可恢复**：漏关会把账户串到下一个任务。
 */
class LlmAccountContextTest {

    @Test
    void openSetsAndCloseRestoresPrevious() {
        assertNull(LlmAccountContext.currentOrNull());

        try (var outer = LlmAccountContext.open("alpha")) {
            assertEquals("alpha", LlmAccountContext.currentOrNull());
            try (var inner = LlmAccountContext.open("beta")) {
                assertEquals("beta", LlmAccountContext.currentOrNull());
            }
            assertEquals("alpha", LlmAccountContext.currentOrNull(), "内层关闭后回到外层");
        }
        assertNull(LlmAccountContext.currentOrNull(), "最外层关闭后必须清空，不能残留池线程");
    }

    @Test
    void nullOrBlankIsANoop() {
        try (var outer = LlmAccountContext.open("alpha")) {
            try (var noop = LlmAccountContext.open(null)) {
                assertEquals("alpha", LlmAccountContext.currentOrNull());
            }
            try (var noop = LlmAccountContext.open("  ")) {
                assertEquals("alpha", LlmAccountContext.currentOrNull());
            }
        }
        assertNull(LlmAccountContext.currentOrNull());
    }

    @Test
    void wrapCarriesTheAccountIntoAnotherThread() throws Exception {
        try (var outer = LlmAccountContext.open("alpha")) {
            var seen = new AtomicReference<String>();
            Thread.ofVirtual().start(LlmAccountContext.wrap(
                () -> seen.set(LlmAccountContext.currentOrNull()))).join();
            assertEquals("alpha", seen.get());

            try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                var callableSeen = pool
                    .submit(LlmAccountContext.wrap(() -> LlmAccountContext.currentOrNull()))
                    .get();
                assertEquals("alpha", callableSeen);
            }
        }
    }
}
