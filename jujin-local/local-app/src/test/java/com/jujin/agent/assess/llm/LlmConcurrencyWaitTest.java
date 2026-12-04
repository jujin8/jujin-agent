package com.jujin.agent.assess.llm;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全局并发槽位被占满时：**说出来**，而不是无声地等下去。
 *
 * <p>旧实现用 {@code Semaphore.acquire()} / {@code acquireUninterruptibly()} —— 没有上限。
 * 8 个槽位一旦被挂死的调用占住（半死连接、流式中途卡住），后面每个分析师都停在
 * "starting" 之后再没有下文：日志里只有开始、没有失败，用户看到的就是"整个请求没回复"。
 *
 * <p>这条测试把上限缩到 1 秒，先占满槽位，再确认调用方拿到的是**明确的错误**。
 */
class LlmConcurrencyWaitTest {

    @Test
    void aSaturatedPoolFailsLoudlyInsteadOfWaitingForever() {
        var sem = LlmClientDefault.globalConcurrency();
        int held = sem.drainPermits();
        assertTrue(held > 0, "测试开始时应能拿到槽位");
        try {
            var client = new LlmClientDefault("k", "http://127.0.0.1:9/v1", "stub", 128)
                .acquireTimeoutSeconds(1);

            assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
                var e = assertThrows(IOException.class,
                    () -> client.chatStructured("You are an analyst.", "600519"),
                    "槽位被占满时必须有限时间内失败，而不是永久阻塞");
                assertTrue(String.valueOf(e.getMessage()).contains("并发槽位"),
                    "错误串要说得清是等槽位超时：" + e.getMessage());
            });
        } finally {
            sem.release(held);
        }
        assertTrue(sem.availablePermits() >= held, "槽位必须还回去，否则后续调用全被拖死");
    }
}
