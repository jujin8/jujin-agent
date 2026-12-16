package com.jujin.agent.llm;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * LLM 的 HTTP 传输层 —— 连接池、鉴权、并发槽位、主/备网关故障转移、响应外壳解析。
 *
 * <p>从 {@link LlmClientDefault} 抽出。抽出的边界是「一次请求怎么发出去、怎么回来」：
 * 请求体形状在 {@link LlmRequestBuilder}，重试规则在 {@link LlmRetryPolicy}，
 * 正文解析在 {@link LlmResponseParser}；这里只保留与连接和网关有关的部分，
 * 包括两个实战教训：半死连接要 `shutdownNow()` 重建，以及并发槽位必须有等待上限。
 */
final class LlmHttpTransport {

    private static final Logger LOG = LoggerFactory.getLogger(LlmHttpTransport.class);

    /** 我们自己的发送 deadline（秒）— 兜底 HttpRequest.timeout 不触发的路径。 */
    static final int DEFAULT_DEADLINE_SECONDS = 150;

    /** 等全局并发槽位的默认上限（秒）— 8 个槽位正常情况毫秒级就能拿到。 */
    static final int DEFAULT_ACQUIRE_TIMEOUT_SECONDS = 60;

    private final String apiKey;
    private final String baseUrl;
    private final String backupUrl;
    private final String model;
    /** 账户密钥解析；null = 只用构造期全局 key（测试/离线）。 */
    private final LlmCredentialSource credentials;
    private volatile HttpClient http;

    /** 单次调用总 deadline（秒）：覆盖「响应头到了、正文卡住」这种 request.timeout 管不到的形态。 */
    private int deadlineSeconds = DEFAULT_DEADLINE_SECONDS;

    /**
     * 等一个全局并发槽位的上限（秒）。
     *
     * <p>旧实现是 {@code acquire()} / {@code acquireUninterruptibly()} —— 无上限。
     * 槽位一旦被挂死的调用占满（半死连接、流式正文卡住），后面每个调用都停在原地，
     * 日志里只有开始没有失败：对用户就是「整个请求没下文」。等不到必须说出来。
     */
    private int acquireTimeoutSeconds = DEFAULT_ACQUIRE_TIMEOUT_SECONDS;

    LlmHttpTransport(String apiKey, String baseUrl, String backupUrl, String model) {
        this(apiKey, baseUrl, backupUrl, model, null);
    }

    LlmHttpTransport(String apiKey, String baseUrl, String backupUrl, String model,
                     LlmCredentialSource credentials) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.backupUrl = backupUrl;
        this.model = model;
        this.credentials = credentials;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    String baseUrl() { return baseUrl; }

    String backupUrl() { return backupUrl; }

    String endpoint(String path) { return baseUrl + path; }

    HttpClient http() { return http; }

    int deadlineSeconds() { return deadlineSeconds; }

    void deadlineSeconds(int seconds) { this.deadlineSeconds = Math.max(1, seconds); }

    void acquireTimeoutSeconds(int seconds) { this.acquireTimeoutSeconds = Math.max(1, seconds); }

    /** 关闭连接池（客户端被淘汰时用；在途请求不保证完成）。 */
    void close() {
        try {
            http.shutdownNow();
        } catch (RuntimeException e) {
            LOG.debug("[llm] 关闭 HttpClient 失败: {}", e.getMessage());
        }
    }

    int acquireTimeoutSeconds() { return acquireTimeoutSeconds; }

    LlmHealth health() {
        String auth = authorization();
        if (auth == null || auth.isBlank() || auth.equals("Bearer ")) {
            return new LlmHealth(LlmHealth.Status.MISSING_KEY, 0, 0, "LLM key/token missing");
        }
        long t0 = System.nanoTime();
        try {
            var req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/models"))
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(3))
                .GET().build();
            var resp = http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .orTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .join();
            long ms = (System.nanoTime() - t0) / 1_000_000;
            int code = resp.statusCode();
            var status = switch (code) {
                case 200 -> LlmHealth.Status.READY;
                case 401, 403 -> LlmHealth.Status.INVALID_KEY;
                case 402 -> LlmHealth.Status.INSUFFICIENT_BALANCE;
                case 429 -> LlmHealth.Status.RATE_LIMITED;
                case 404, 405, 501 -> LlmHealth.Status.UNSUPPORTED;
                default -> code >= 500 ? LlmHealth.Status.UNREACHABLE : LlmHealth.Status.UNKNOWN;
            };
            return new LlmHealth(status, code, ms,
                code == 200 ? "models ok" : "HTTP " + code);
        } catch (java.util.concurrent.CompletionException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            var cause = e.getCause() != null ? e.getCause() : e;
            return new LlmHealth(LlmHealth.Status.UNREACHABLE, 0, ms,
                "health request failed: " + cause);
        } catch (RuntimeException e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return new LlmHealth(LlmHealth.Status.UNREACHABLE, 0, ms,
                "health request failed: " + e.getMessage());
        }
    }

    LlmRawMessage call(String body) throws IOException, InterruptedException {
        var permit = acquirePermit();
        if (permit == null) {
            throw new IOException("LLM 并发槽位等待超时（" + acquireTimeoutSeconds
                + "s）：上游占用未释放，本次请求未发出");
        }
        try {
            try {
                return callAt(baseUrl, body);
            } catch (IOException primary) {
                if (primary instanceof LlmApiException api && !api.retryable()) throw primary;
                // 连接级失败（超时/半死连接/IO 中断）→ 先重建 client 丢掉连接池里的
                // 坏连接，再走备份网关。不做这步，重试仍从同一坏池取连接，表现为
                // "每次重试都挂满 deadline"（2026-10-15 实测）。
                if (LlmRetryPolicy.isConnectionLevel(primary)) rebuildClient();
                // 故障转移：主网关失败（网络/超时/5xx/429）→ 备份网关重试一次。
                // 修复：LLM_BACKUP_URL 此前只存不用（文档宣称的故障转移从未生效）。
                if (backupUrl == null || backupUrl.isBlank()) throw primary;
                LOG.warn("LLM primary {} failed ({}), failing over to backup {}",
                    baseUrl, primary.getMessage(), backupUrl);
                try {
                    return callAt(backupUrl, body);
                } catch (IOException backup) {
                    if (LlmRetryPolicy.isConnectionLevel(backup)) rebuildClient();
                    throw backup;
                }
            }
        } finally {
            permit.release();
        }
    }

    /**
     * 等一个全局并发槽位，**有上限**。
     *
     * @return null = 等满了上限也没拿到（调用方负责把这件事说出来）
     */
    java.util.concurrent.Semaphore acquirePermit() throws IOException {
        var sem = LlmClientDefault.globalConcurrency();
        try {
            return sem.tryAcquire(acquireTimeoutSeconds,
                java.util.concurrent.TimeUnit.SECONDS) ? sem : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LlmApiException.interrupted("LLM 并发槽位等待被中断", e);
        }
    }

    /**
     * 丢弃当前 HttpClient 及其连接池（半死连接的唯一出路）。
     *
     * <p><b>必须用 {@code shutdownNow()} 而不是 {@code close()}</b>：{@code close()} 会**等待**
     * 所有在途请求结束，而我们要丢掉的恰恰是"响应头已到、正文卡住"的连接 ——
     * 它可能永远不结束，于是这里死等，把调用线程（以及整次诊断）永久挂住。
     * 2026-11-11 用"响应中途断开"的桩实跑抓到：政策分析师在 150 秒超时后走到这里就再没有下文，
     * 300 秒后 HTTP 请求仍未返回。
     */
    private synchronized void rebuildClient() {
        var stale = http;
        http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
        // 只淘汰旧 client 的空闲连接并交给它完成在途请求，不能 shutdownNow 打断同端点的并发
        // 分析师/聊天流请求；旧 client 在途请求结束后自行回收。
        if (stale != null) {
            try { stale.shutdown(); } catch (Exception ignored) {}
        }
        LOG.warn("LLM HttpClient rebuilt — retired stale pooled connections");
    }

    /**
     * 本次调用的 Bearer —— 账户自己的 key 优先，否则用构造期全局 key。
     *
     * <p>这是**唯一**的 Bearer 产出点：非流式 `callAt`、流式请求、健康探测都走这里，
     * 因此只要账户上下文正确，三条路径不会各用各的 key。
     */
    String authorization() {
        String key = apiKey;
        String account = com.jujin.agent.runtime.identity.LlmAccountContext.currentOrNull();
        if (credentials != null && account != null) {
            String own = credentials.resolve(account);
            if (own != null && !own.isBlank()) key = own;
        }
        if (key == null || key.isBlank()) return "";
        return "Bearer " + key;
    }

    private LlmRawMessage callAt(String gatewayUrl, String body) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(gatewayUrl + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", authorization())
            .timeout(Duration.ofSeconds(Math.min(120, deadlineSeconds)))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        // 自己的 deadline：实测 JDK HttpClient 在连接池里的 keep-alive 连接被服务端
        // 关闭后，会把请求写进半死 socket 并永久等待——HttpRequest.timeout 在该路径
        // 下不触发（表现为"服务活着但所有 LLM 调用挂死"，2026-10-15 实测两次）。
        // sendAsync + orTimeout 至少保证调用方能拿到异常走重试/换网关。
        HttpResponse<String> resp;
        var rawFuture = http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
        try {
            resp = rawFuture
                .orTimeout(deadlineSeconds, java.util.concurrent.TimeUnit.SECONDS)
                .join();
        } catch (java.util.concurrent.CompletionException ce) {
            Throwable cause = ce.getCause() != null ? ce.getCause() : ce;
            if (cause instanceof InterruptedException || LlmRetryPolicy.isInterruption(cause)) {
                rawFuture.cancel(true);
                Thread.currentThread().interrupt();
                throw LlmApiException.interrupted("LLM request interrupted", cause);
            }
            if (cause instanceof java.util.concurrent.TimeoutException) {
                rawFuture.cancel(true);
                throw LlmApiException.network("LLM request deadline exceeded ("
                    + deadlineSeconds + "s) — stale connection?", cause);
            }
            if (cause instanceof IOException ioe) {
                throw LlmApiException.network("LLM request failed: " + cause, ioe);
            }
            throw LlmApiException.network("LLM request failed: " + cause, cause);
        }
        if (Thread.currentThread().isInterrupted()) {
            throw LlmApiException.interrupted("LLM request cancelled", null);
        }
        if (resp.statusCode() != 200) {
            throw LlmApiException.http(resp.statusCode(), resp.body());
        }
        if (resp.body() == null || resp.body().isBlank()) {
            // 200 但 0 字节：连 OpenAI 外壳都没有。原来这里直接抛 JsonUtils 的解析异常
            //（"Unexpected end of input at index 0"），排障时看不出是"响应是空的"还是"模型乱写"。
            throw LlmApiException.protocol("LLM returned empty body (HTTP 200, 0 bytes) — "
                + "代理/网关截断或上游异常");
        }
        JsonObject json;
        try {
            json = JsonUtils.parseObject(resp.body());
        } catch (RuntimeException e) {
            throw new LlmApiException(LlmApiException.Kind.PROTOCOL, 0,
                "LLM response body is not JSON (HTTP 200, " + resp.body().length()
                    + " bytes): " + e.getMessage(), false, null, e);
        }
        // 用量与缓存命中：非流式没有"首 token"概念，传 -1 表示无样本
        try {
            LlmUsageTracker.recordFromUsage(model,
                json == null ? null : json.getObject("usage"), -1);
        } catch (RuntimeException ignored) {
            // 计量绝不打断请求
        }
        // 模型版本快照：供应商给的自我标识（system_fingerprint / 回显 model）——
        // 配置没变但实现变了，只有它能发现（见 ModelVersion 的说明与局限）
        if (json != null) {
            try {
                com.jujin.agent.llm.ModelVersion.observe(model, gatewayUrl,
                    json.getString("model"), json.getString("system_fingerprint"));
            } catch (RuntimeException ignored) {
                // 观测失败绝不打断请求
            }
        }
        JsonArray choices = json != null ? json.getArray("choices") : null;
        if (choices == null || choices.isEmpty()) throw LlmApiException.protocol("LLM returned empty choices");
        JsonObject choice0 = choices.getObject(0);
        JsonObject msg = choice0.getObject("message");
        if (msg == null) throw LlmApiException.protocol("LLM response missing message");
        String content = msg.getString("content");
        String finish = choice0.getString("finish_reason");
        if ((content == null || content.isBlank()) && !"tool_calls".equals(finish)) {
            JsonObject usage = json.getObject("usage");
            String reasoning = msg.getString("reasoning_content");
            LOG.warn("LLM EMPTY CONTENT: model={} reqChars={} respLen={} finish={} usage={} reasoningLen={}",
                model, body.length(), resp.body().length(),
                finish != null ? finish : "?",
                usage != null ? usage.toString() : "?",
                reasoning != null ? reasoning.length() : -1);
        }
        return new LlmRawMessage(msg, finish, json.getObject("usage"));
    }
}
