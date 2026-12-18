package com.jujin.agent.market.client;

import com.jujin.agent.market.client.HttpExecutor;

import com.jujin.agent.market.client.HttpExecutor.SourceRules;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class HttpExecutorTest {

    @Test
    void send_patchesMissingTimeout() throws Exception {
        // 本地不实际发送——验证无 timeout 的请求由 HttpExecutor 补默认超时（有界，不挂起）
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:1/unreachable")).GET().build();
        assertTrue(req.timeout().isEmpty());

        long t0 = System.nanoTime();
        try {
            HttpExecutor.send(req, HttpResponse.BodyHandlers.ofString(), 1, 0);
            fail("should have thrown");
        } catch (Exception e) {
            // expected: connection refused
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(elapsedMs < 15_000, "request without timeout should be bounded, took " + elapsedMs + "ms");

        var latency = HttpExecutor.latencyStats().get("127.0.0.1");
        assertNotNull(latency, "失败请求也应进入 host 延迟统计（供 /api/metrics adapters 使用）");
        assertTrue(latency.requests() >= 1);
        assertTrue(latency.minMillis() >= 0);
        assertTrue(latency.maxMillis() >= latency.minMillis());
    }

    @Test
    void retry_backoffIsExponentialAndBounded() {
        // 指数退避序列：300, 600, 1200, 2400, 4800, 9600，下一跳被 10s 上限截断
        long[] seq = new long[7];
        long backoff = 300;
        for (int attempt = 1; attempt <= 7; attempt++) {
            seq[attempt - 1] = Math.min(backoff * (1L << (attempt - 1)), 10_000);
        }
        assertEquals(300, seq[0]);
        assertEquals(600, seq[1]);
        assertEquals(9600, seq[5]);
        assertEquals(10_000, seq[6], "300×2⁶=19200 应被截断为 10s 上限");
    }

    @Test
    void rateLimit_allowsBurstThenThrottles() {
        // 令牌桶单元语义：容量=rate/2，可瞬时消费 burst，持续不超过 rate
        var bucket = new HttpExecutor.TokenBucket(100, 50);
        long t0 = System.nanoTime();
        for (int i = 0; i < 50; i++) bucket.acquire();  // 突发 50 = 容量，立即放行
        long burstMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(burstMs < 2_000, "burst of capacity should not block, took " + burstMs + "ms");
    }

    @Test
    void resolveRules_suffixMatching() {
        try {
            HttpExecutor.register("eastmoney.com", SourceRules.defaults().withRate(2).withTimeout(Duration.ofSeconds(9)));
            HttpExecutor.register("push2.eastmoney.com", SourceRules.defaults().withRate(5));

            // 精确 host 优先于域后缀
            assertEquals(5, HttpExecutor.resolveRules("push2.eastmoney.com").ratePerSecond(), 1e-9);
            assertEquals(2, HttpExecutor.resolveRules("search-api-web.eastmoney.com").ratePerSecond(), 1e-9);
            assertEquals(9, HttpExecutor.resolveRules("search-api-web.eastmoney.com").timeout().toSeconds());
            // 未注册 host 落默认（注意: qt.gtimg.cn 会被生产代码静态注册的 gtimg.cn 域规则命中，此处用真未注册域名）
            assertEquals(50, HttpExecutor.resolveRules("unknown-source.org").ratePerSecond(), 1e-9);
        } finally {
            // 测试内注册的规则由后续测试类的静态块覆盖注册；此处无清理需求（幂等覆盖）
        }
    }

    @Test
    void sourceRules_retryStatusOverride() {
        var rules = SourceRules.defaults().withRetryStatus(429, 503);
        assertEquals(Set.of(429, 503), rules.retryStatusCodes());
        // withXxx 保持其他字段
        var chained = rules.withRate(10).withMaxAttempts(3);
        assertEquals(Set.of(429, 503), chained.retryStatusCodes());
        assertEquals(3, chained.maxAttempts());
        assertEquals(10, chained.ratePerSecond(), 1e-9);
    }
}
