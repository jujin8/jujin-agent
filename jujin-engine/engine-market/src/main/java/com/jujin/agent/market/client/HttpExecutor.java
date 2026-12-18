package com.jujin.agent.market.client;

import com.jujin.agent.config.DataUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据层统一 HTTP 执行器 — 超时补丁 + 按源限流 + 指数退避重试。
 *
 * <p>与 {@link DataUtils#HTTP}（共享连接池）配合，为所有 client 提供一致的传输保障：
 * <ul>
 *   <li><b>读超时补丁</b>：请求未显式设置 {@code HttpRequest.timeout()} 时
 *       自动补超时（默认 10s，可按源配置）— 杜绝慢源请求无限挂起；</li>
 *   <li><b>按源令牌桶限流</b>：每主机默认 50 req/s（突发 25），可按源配置；
 *       并发采集时防止触发数据源风控；</li>
 *   <li><b>指数退避重试</b>：默认 2 次、退避 300ms×2ⁿ（上限 10s），对传输失败重试；
 *       可按源扩展为对指定 HTTP 状态码（如 429/5xx）重试；</li>
 * </ul>
 *
 * <p><b>按源规则</b>：{@link #register(String, SourceRules)} 为数据源（host 或域后缀）
 * 注册独立规则 — 超时/重试/限流/状态码重试集中在此配置，各 client 的请求内不再散落
 * 超时数值。最长域后缀优先匹配（精确 host &gt; *.example.com &gt; 默认）。
 *
 * <p>无状态静态类 — 线程安全；复用 {@link DataUtils#HTTP} 连接池，不新增连接/资源。
 */
public final class HttpExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(HttpExecutor.class);

    /** 默认读超时（无源规则时）。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    /** 默认重试次数（含首次）。 */
    public static final int DEFAULT_MAX_ATTEMPTS = 2;

    /** 默认退避基准（ms），按 2ⁿ 指数增长，上限 {@link #MAX_BACKOFF_MS}。 */
    public static final long DEFAULT_BACKOFF_MS = 300;

    private static final long MAX_BACKOFF_MS = 10_000;

    /** 默认每主机限流：50 req/s，突发容量 rate/2。 */
    private static final double DEFAULT_RATE_PER_HOST = 50.0;

    private static final ConcurrentHashMap<String, SourceRules> SOURCE_RULES = new ConcurrentHashMap<>();

    /** 每 host 观测计数 —— 用来回答"哪个渠道被推得太狠"（429/403 是封禁前兆）。 */
    public record HostStats(String host, double ratePerSecond, long requests,
                            long status429, long status403, long errors, long totalMillis) {
        public double avgMillis() {
            return requests == 0 ? 0 : (double) totalMillis / requests;
        }
    }

    /** 单个 host 的请求耗时统计（毫秒，供 `/api/metrics` 的 adapters 使用）。 */
    public record HostLatency(String host, long requests, long avgMillis,
                              long minMillis, long maxMillis) {}

    private static final ConcurrentHashMap<String, long[]> COUNTERS = new ConcurrentHashMap<>();
    // 索引：0=requests 1=429 2=403 3=errors 4=totalMillis 5=minMillis 6=maxMillis

    private static long[] countersFor(String host) {
        return COUNTERS.computeIfAbsent(host.toLowerCase(java.util.Locale.ROOT),
            h -> new long[] {0, 0, 0, 0, 0, Long.MAX_VALUE, Long.MIN_VALUE});
    }

    private static void count(String host, int idx, long delta) {
        if (host == null) return;
        countersFor(host)[idx] += delta;
    }

    private static void observe(String host, long millis) {
        if (host == null) return;
        long[] c = countersFor(host);
        long elapsed = Math.max(0, millis);
        synchronized (c) {
            c[4] += elapsed;
            if (elapsed < c[5]) c[5] = elapsed;
            if (elapsed > c[6]) c[6] = elapsed;
        }
    }

    /** 全部 host 的延迟快照（只含已有请求的 host，按 host 排序）。 */
    public static java.util.Map<String, HostLatency> latencyStats() {
        var out = new java.util.TreeMap<String, HostLatency>();
        COUNTERS.forEach((host, c) -> {
            long requests;
            long totalMillis;
            long min;
            long max;
            synchronized (c) {
                requests = c[0];
                totalMillis = c[4];
                min = c[5];
                max = c[6];
            }
            if (requests <= 0) return;
            out.put(host, new HostLatency(host, requests, totalMillis / requests,
                min == Long.MAX_VALUE ? 0 : min,
                max == Long.MIN_VALUE ? 0 : max));
        });
        return out;
    }

    /** 全部 host 的观测快照（按请求数降序）。 */
    public static java.util.List<HostStats> stats() {
        var out = new java.util.ArrayList<HostStats>();
        COUNTERS.forEach((host, c) -> {
            // 用**后缀解析**而不是精确 get：规则按域后缀注册（gtimg.cn 覆盖所有子域），
            // 精确查会显示成 -1（"未配规则"），把真问题掩盖掉（实测踩过）
            var rules = resolveRules(host);
            out.add(new HostStats(host, rules == null ? -1 : rules.ratePerSecond(),
                c[0], c[1], c[2], c[3], c[4]));
        });
        out.sort((a, b) -> Long.compare(b.requests(), a.requests()));
        return out;
    }
    private static final ConcurrentHashMap<String, TokenBucket> LIMITERS = new ConcurrentHashMap<>();

    /** 缺省规则（新数据源未注册时）。 */
    private static volatile SourceRules defaultRules =
        new SourceRules(DEFAULT_TIMEOUT, DEFAULT_MAX_ATTEMPTS, DEFAULT_BACKOFF_MS,
            DEFAULT_RATE_PER_HOST, Set.of());

    private HttpExecutor() {}

    // ═══════════════════════════════════════════════════════════════
    // 按源规则配置
    // ═══════════════════════════════════════════════════════════════

    /**
     * 每个数据源自己的传输规则 — 超时/重试/限流/状态码重试集中配置。
     *
     * @param timeout         读超时（请求未显式设置时补此值）
     * @param maxAttempts     最多尝试次数（含首次，1=不重试）
     * @param backoffMillis   退避基准（ms），指数增长 2ⁿ，上限 10s
     * @param ratePerSecond   每主机每秒请求数上限（0=不限流）
     * @param retryStatusCodes 命中这些 HTTP 状态码时重试（如 429/5xx；空=仅传输失败重试）
     */
    public record SourceRules(
        Duration timeout,
        int maxAttempts,
        long backoffMillis,
        double ratePerSecond,
        Set<Integer> retryStatusCodes) {

        public SourceRules {
            if (timeout == null) timeout = DEFAULT_TIMEOUT;
            if (maxAttempts < 1) maxAttempts = 1;
            if (backoffMillis < 0) backoffMillis = 0;
            if (retryStatusCodes == null) retryStatusCodes = Set.of();
        }

        public static SourceRules defaults() {
            return new SourceRules(DEFAULT_TIMEOUT, DEFAULT_MAX_ATTEMPTS, DEFAULT_BACKOFF_MS,
                DEFAULT_RATE_PER_HOST, Set.of());
        }

        public SourceRules withTimeout(Duration t) { return new SourceRules(t, maxAttempts, backoffMillis, ratePerSecond, retryStatusCodes); }
        public SourceRules withMaxAttempts(int n) { return new SourceRules(timeout, n, backoffMillis, ratePerSecond, retryStatusCodes); }
        public SourceRules withBackoff(long ms) { return new SourceRules(timeout, maxAttempts, ms, ratePerSecond, retryStatusCodes); }
        public SourceRules withRate(double r) { return new SourceRules(timeout, maxAttempts, backoffMillis, r, retryStatusCodes); }
        public SourceRules withRetryStatus(int... codes) {
            var set = new java.util.HashSet<Integer>();
            for (int c : codes) set.add(c);
            return new SourceRules(timeout, maxAttempts, backoffMillis, ratePerSecond, Set.copyOf(set));
        }
    }

    /**
     * 注册数据源规则。hostKey 支持域后缀匹配：{@code "eastmoney.com"} 匹配
     * {@code push2.eastmoney.com}；精确 host 优先于后缀。
     */
    public static void register(String hostKey, SourceRules rules) {
        if (hostKey == null || hostKey.isBlank()) return;
        SOURCE_RULES.put(hostKey.strip().toLowerCase(java.util.Locale.ROOT), rules);
    }

    /** 解析 host 的规则：最长域后缀匹配 → 默认。 */
    static SourceRules resolveRules(String host) {
        if (host == null || host.isBlank()) return defaultRules;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        SourceRules best = null;
        int bestLen = -1;
        for (var e : SOURCE_RULES.entrySet()) {
            String key = e.getKey();
            if (h.equals(key) || h.endsWith("." + key)) {
                if (key.length() > bestLen) {
                    best = e.getValue();
                    bestLen = key.length();
                }
            }
        }
        return best != null ? best : defaultRules;
    }

    // ═══════════════════════════════════════════════════════════════
    // 统一发送入口
    // ═══════════════════════════════════════════════════════════════

    /** 用源规则（或默认）发送。 */
    public static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return send(request, handler, (SourceRules) null);
    }

    /** 用 per-call 重试选项发送（覆盖源规则的 maxAttempts/backoff，超时与限流仍按源规则）。 */
    public static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                           int maxAttempts, long backoffMillis)
            throws IOException, InterruptedException {
        SourceRules base = resolveRules(request.uri().getHost());
        SourceRules rules = new SourceRules(base.timeout(), maxAttempts, backoffMillis,
            base.ratePerSecond(), base.retryStatusCodes());
        return send(request, handler, rules);
    }

    private static <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                            SourceRules explicit)
            throws IOException, InterruptedException {
        String host = request.uri().getHost();
        SourceRules rules = explicit != null ? explicit : resolveRules(host);
        HttpRequest effective = patchTimeout(request, rules.timeout());

        IOException lastIo = null;
        HttpResponse<T> lastResp = null;
        for (int attempt = 1; attempt <= rules.maxAttempts(); attempt++) {
            // 每次尝试都取令牌 — 旧实现循环外取一次，429/失败重试期间
            // 该主机实际收到 maxAttempts 倍限流上限的流量（历史缺陷）。
            acquire(host, rules.ratePerSecond());
            long t0 = System.currentTimeMillis();
            try {
                lastResp = DataUtils.HTTP.send(effective, handler);
                long elapsedMs = System.currentTimeMillis() - t0;
                count(host, 0, 1);
                observe(host, elapsedMs);
                if (lastResp.statusCode() == 429) count(host, 1, 1);
                if (lastResp.statusCode() == 403) count(host, 2, 1);
                if (!rules.retryStatusCodes().isEmpty()
                        && rules.retryStatusCodes().contains(lastResp.statusCode())
                        && attempt < rules.maxAttempts()) {
                    backoff(attempt, rules.backoffMillis());
                    continue;
                }
                return lastResp;
            } catch (IOException e) {
                lastIo = e;
                long elapsedMs = System.currentTimeMillis() - t0;
                count(host, 0, 1);
                count(host, 3, 1);
                observe(host, elapsedMs);
                if (attempt < rules.maxAttempts()) backoff(attempt, rules.backoffMillis());
            }
        }
        if (lastIo != null) throw lastIo;
        return lastResp;
    }

    /** 指数退避（基准×2ⁿ，上限 10s）。 */
    private static void backoff(int attempt, long backoffMillis) throws InterruptedException {
        long wait = Math.min(backoffMillis * (1L << (attempt - 1)), MAX_BACKOFF_MS);
        if (wait > 0) Thread.sleep(wait);
    }

    /** 请求未设读超时则补源规则超时（HttpRequest 不可变，经复制构造器重建）。 */
    private static HttpRequest patchTimeout(HttpRequest request, Duration timeout) {
        if (request.timeout().isPresent()) return request;
        return HttpRequest.newBuilder(request, (name, value) -> true)
            .timeout(timeout)
            .build();
    }

    // ═══════════════════════════════════════════════════════════════
    // 按 host 限流
    // ═══════════════════════════════════════════════════════════════

    private static void acquire(String host, double rate) {
        if (rate <= 0 || host == null || host.isBlank()) return;
        // compute 而非 computeIfAbsent — 规则晚于首个请求注册（类加载顺序）
        // 时旧桶速率会永久生效；现在速率变化即重建桶。
        LIMITERS.compute(host.toLowerCase(java.util.Locale.ROOT),
            (h, bucket) -> bucket != null && bucket.rate == rate
                ? bucket : new TokenBucket(rate, rate / 2)).acquire();
    }

    /** 令牌桶：允许 rate/s 持续 + burst 突发，线程安全。 */
    static final class TokenBucket {
        private final double rate;
        private final double capacity;
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(double rate, double capacity) {
            this.rate = rate;
            this.capacity = capacity;
            this.tokens = capacity;
            this.lastRefillNanos = System.nanoTime();
        }

        synchronized void acquire() {
            long now = System.nanoTime();
            refill(now);
            if (tokens >= 1) {
                tokens -= 1;
                return;
            }
            double waitSec = (1 - tokens) / rate;
            try {
                Thread.sleep((long) (waitSec * 1000) + 1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            now = System.nanoTime();
            refill(now);
            tokens -= 1;
        }

        private void refill(long now) {
            double elapsed = (now - lastRefillNanos) / 1e9;
            tokens = Math.min(capacity, tokens + elapsed * rate);
            lastRefillNanos = now;
        }
    }
}
