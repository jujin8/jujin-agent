package com.jujin.agent.data;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 东财 API 统一限流入口。
 *
 * <p>参考 a-stock-data 的 {@code em_get()} 设计：串行限流 + 随机抖动 + 自动重试。
 * 所有 eastmoney.com 接口都应通过此限流器发送，避免高频请求触发 IP 封禁。
 *
 * <p>限流策略：
 * <ul>
 *   <li>两次请求最小间隔 {@link #minIntervalMs}（默认 1000ms）+ 随机抖动 100~500ms</li>
 *   <li>429/5xx 自动重试（指数退避，最多 3 次），403 不重试（东财风控信号）</li>
 *   <li>底层复用 {@link HttpGateway} 的连接池</li>
 * </ul>
 *
 * <p><b>使用方式：</b>注入此类后，所有发往 eastmoney.com 的请求调用
 * {@link #send(HttpRequest)} 替代 {@link HttpGateway#send(HttpRequest)}。
 */
public final class EastMoneyRateLimiter {

    private static final Logger LOG = LoggerFactory.getLogger(EastMoneyRateLimiter.class);

    /** 默认最小间隔 1000ms */
    private static final long DEFAULT_MIN_INTERVAL_MS = 1000;
    /** 随机抖动范围: 100~500ms */
    private static final long JITTER_MIN_MS = 100;
    private static final long JITTER_MAX_MS = 500;
    /** 最大重试次数 */
    private static final int MAX_RETRIES = 3;

    private final HttpGateway http;
    private final long minIntervalMs;
    /** 上次调用时间戳（nanoTime 单调时钟，不受系统时间调整影响） */
    private final AtomicLong lastCallNanos = new AtomicLong(0);

    @Inject
    public EastMoneyRateLimiter(
        HttpGateway http,
        @Value("${eastmoney.minIntervalMs:1000}") long minIntervalMs
    ) {
        this.http = http;
        this.minIntervalMs = minIntervalMs > 0 ? minIntervalMs : DEFAULT_MIN_INTERVAL_MS;
    }

    /**
     * 发送请求（自动限流 + 重试）。
     * 在发送前等待足够的时间使两次调用间隔 ≥ minIntervalMs + 随机抖动。
     * 429/5xx 自动重试（最多 3 次，指数退避），403 不重试直接抛。
     */
    public HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        // 1. 限流等待
        throttle();

        // 2. 发送 + 重试
        IOException lastIo = null;
        for (int attempt = 1; attempt <= MAX_RETRIES; attempt++) {
            try {
                var resp = http.send(request);

                // 403 = 风控信号，不重试
                if (resp.statusCode() == 403) {
                    LOG.warn("EastMoney 403 (IP blocked?) on {}: {}",
                        request.uri().getHost(), resp.body().length() > 100 ? resp.body().substring(0, 100) : resp.body());
                    return resp;
                }

                // 429/5xx → 重试（指数退避）
                if (resp.statusCode() == 429 || resp.statusCode() >= 500) {
                    if (attempt < MAX_RETRIES) {
                        long backoff = (long) (Math.pow(2, attempt) * 500);
                        LOG.warn("EastMoney {} on attempt {}/{}, backing off {}ms",
                            resp.statusCode(), attempt, MAX_RETRIES, backoff);
                        Thread.sleep(backoff + ThreadLocalRandom.current().nextLong(0, 500));
                        // 重试前再 throttle 一次
                        throttle();
                        continue;
                    }
                }

                return resp;
            } catch (IOException e) {
                lastIo = e;
                if (attempt < MAX_RETRIES) {
                    long backoff = (long) (Math.pow(2, attempt) * 500);
                    LOG.warn("EastMoney IO error on attempt {}/{}: {}, backing off {}ms",
                        attempt, MAX_RETRIES, e.getMessage(), backoff);
                    Thread.sleep(backoff + ThreadLocalRandom.current().nextLong(0, 500));
                }
            }
        }

        if (lastIo != null) throw lastIo;
        return http.send(request); // fallback
    }

    /**
     * 限流等待：保证两次返回之间的间隔 ≥ minIntervalMs + 随机抖动。
     * 使用 System.nanoTime() 单调时钟，不受系统时间调整影响。
     */
    private void throttle() throws InterruptedException {
        long now = System.nanoTime();
        long last = lastCallNanos.get();
        long elapsedMs = (now - last) / 1_000_000;
        long waitMs = minIntervalMs - elapsedMs;

        if (waitMs > 0) {
            long jitter = ThreadLocalRandom.current().nextLong(JITTER_MIN_MS, JITTER_MAX_MS);
            long totalWait = waitMs + jitter;
            if (totalWait > 0) {
                Thread.sleep(totalWait);
            }
        }

        lastCallNanos.set(System.nanoTime());
    }

    /** Reset throttle timer (e.g. after a long pause in batch processing). */
    public void reset() {
        lastCallNanos.set(0);
        LOG.debug("EastMoney rate limiter reset");
    }
}
