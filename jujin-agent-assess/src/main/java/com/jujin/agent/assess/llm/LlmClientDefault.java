package com.jujin.agent.assess.llm;

import com.jujin.agent.assess.core.LlmUsageTracker;

import com.jujin.agent.runtime.event.LlmStreamParser;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认 LLM 客户端 — 通过 HTTP 调用 DeepSeek/OpenAI 兼容 API。
 *
 * <p>单例无状态, 字段全为不可变配置。
 *
 * @see LlmClient
 */
public class LlmClientDefault implements LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(LlmClientDefault.class);

    /** LLM 默认值常量 — @Value 与构造体 fallback 共用，避免双份漂移。 */
    static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    static final String DEFAULT_FAST_MODEL = "deepseek-v4-flash";
    static final String DEFAULT_DEEP_MODEL = "deepseek-v4-pro";

    /** chatWithTools 终态返回散文（非 JSON）时的回退包装键 — ManagerOutput 据此取回真实综合内容。 */
    public static final String REPLY_KEY = "reply";

    /**
     * 截断重试的 token 预算上限 — 推理模型（thinking + reasoning_effort=high）把
     * 预算吃满时逐次翻倍，到该值为止；再大通常已不是推理长度问题。
     */
    private static final int TRUNCATION_RETRY_MAX_TOKENS = 32768;

    /**
     * 全局 LLM 并发上限 — 7 分析师并行 + 多请求并发 + 批量重放时防止打满上游配额
     * （429 风暴）。所有 LlmClientDefault 实例共享同一信号量。
     * 可用 {@code LLM_MAX_CONCURRENCY} 调整（默认 8）：**由容器启动钩子从
     * SymbolSource 写入**（-D / env / config.json / CLI 都可见），static 初始化
     * 不读环境（2026-11-18 配置来源收口）。
     */
    public static final String MAX_CONCURRENCY_KEY = "LLM_MAX_CONCURRENCY";
    public static final int DEFAULT_MAX_CONCURRENCY = 8;
    private static final com.jujin.freeway.ioc.symbol.SymbolSpec<Integer> MAX_CONCURRENCY =
        com.jujin.freeway.ioc.symbol.SymbolSpec.of(MAX_CONCURRENCY_KEY, Integer.class,
            DEFAULT_MAX_CONCURRENCY, Integer::parseInt);
    /** 只在启动钩子里替换一次；acquire/release 都拿同一个引用（见 acquirePermit）。 */
    private static volatile java.util.concurrent.Semaphore GLOBAL_CONCURRENCY =
        new java.util.concurrent.Semaphore(DEFAULT_MAX_CONCURRENCY, true);

    /**
     * keep-alive 空闲超时（秒）— JDK HttpClient 连接池属性，必须在任何 HttpClient
     * 构建<b>之前</b>设置才生效。短超时让空闲连接及时关闭，从根上减少"半死连接"
     * 被复用的概率（默认 1200s 太长：诊股间隔几分钟就会踩中服务端 idle 关闭）。
     */
    private static final int KEEPALIVE_SECONDS = 30;

    /** 我们自己的发送 deadline（秒）— 兜底 HttpRequest.timeout 不触发的路径。 */
    private static final int DEFAULT_DEADLINE_SECONDS = 150;

    /** 等全局并发槽位的默认上限（秒）— 8 个槽位正常情况毫秒级就能拿到。 */
    private static final int DEFAULT_ACQUIRE_TIMEOUT_SECONDS = 60;

    static {
        // HttpClient 属性在 client 构建时读取；本类 static init 早于任何实例化
        System.setProperty("jdk.httpclient.keepalive.timeout", String.valueOf(KEEPALIVE_SECONDS));
        System.setProperty("jdk.httpclient.keepalive.timeout.h", String.valueOf(KEEPALIVE_SECONDS));
    }

    /** 容器启动钩子调用；{@code null} = 复位为默认值（测试/离线装配）。 */
    public static void configureGlobalConcurrency(
            com.jujin.freeway.ioc.symbol.SymbolSource cfg) {
        int permits = DEFAULT_MAX_CONCURRENCY;
        if (cfg != null) {
            try {
                permits = Math.max(1, cfg.resolve(MAX_CONCURRENCY));
            } catch (RuntimeException e) {
                permits = DEFAULT_MAX_CONCURRENCY;
            }
        }
        GLOBAL_CONCURRENCY = new java.util.concurrent.Semaphore(permits, true);
    }

    /** 当前全局并发槽位数（启动日志/测试；运行中会被已占用槽位扣减）。 */
    public static int globalConcurrencyPermits() {
        return GLOBAL_CONCURRENCY.availablePermits();
    }

    @Override
    public String modelId() {
        return model;
    }

    @Override
    public String providerId() {
        return baseUrl;
    }

    @Override
    public long contextWindowTokens() {
        return contextWindowTokens;
    }

    @Override
    public LlmHealth health() {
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

    private final String apiKey, baseUrl, backupUrl, model;
    /**
     * 备份网关客户端（同一 key/model，指向 {@link #backupUrl}）。
     *
     * <p>主客户端的 {@code callRaw} 已经会在连接级失败时切到备份 URL；这里额外处理
     * **HTTP 200 + 内容拒答**：拒答不是 IOException，不会走那条故障转移，但对政策维度
     * 来说它同样意味着“这一维没了”。备份客户端不设置自己的 backupUrl，最多再试一次。
     */
    private final LlmClientDefault backupClient;
    /** 上下文窗口（token，0 = 未声明 → 上层按保守值兜底）。 */
    private final int contextWindowTokens;
    private final int maxTokens;
    private final boolean thinking;
    private volatile HttpClient http;
    /** 单次调用总 deadline（秒）：覆盖「响应头到了、正文卡住」这种 request.timeout 管不到的形态。 */
    private int deadlineSeconds = DEFAULT_DEADLINE_SECONDS;

    /**
     * 等一个全局并发槽位的上限（秒）。
     *
     * <p>旧实现是 {@code acquire()} / {@code acquireUninterruptibly()} —— **无上限**。
     * 槽位一旦被挂死的调用占满（半死连接、流式正文卡住），后面每个调用都停在原地，
     * 日志里只有开始没有失败：对用户就是"整个请求没下文"。
     * 等不到必须**说出来**，不能变成静默的永久等待。
     */
    private int acquireTimeoutSeconds = DEFAULT_ACQUIRE_TIMEOUT_SECONDS;

    /** 测试用：把等槽位的上限缩到秒级（生产走 {@link #DEFAULT_ACQUIRE_TIMEOUT_SECONDS}）。 */
    LlmClientDefault acquireTimeoutSeconds(int seconds) {
        this.acquireTimeoutSeconds = Math.max(1, seconds);
        return this;
    }

    /** 仅供测试：让"槽位耗尽"这条路径可复现（不对外暴露为能力）。 */
    static java.util.concurrent.Semaphore globalConcurrency() { return GLOBAL_CONCURRENCY; }

    public LlmClientDefault(String apiKey, String baseUrl, String model, int maxTokens) {
        this(apiKey, baseUrl, null, model, maxTokens, false);
    }

    /** 带上下文窗口声明的版本（压缩预算按它推导）。 */
    public LlmClientDefault(String apiKey, String baseUrl, String model, int maxTokens,
                            int contextWindowTokens) {
        this(apiKey, baseUrl, null, model, maxTokens, false, contextWindowTokens);
    }

    public LlmClientDefault(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens
    ) {
        this(apiKey, baseUrl, backupUrl, model, maxTokens, false);
    }

    LlmClientDefault(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens, boolean thinking
    ) {
        this(apiKey, baseUrl, backupUrl, model, maxTokens, thinking, 0);
    }

    /**
     * 测试用工厂：把单次调用的 deadline 缩到秒级。
     *
     * <p>为什么不用构造器：5 个参数的构造器已经被 `(key, baseUrl, backupUrl, model, maxTokens)` 占用，
     * 再加一个同 erasure 的会编译冲突；起个名字也更清楚这是"只在测试里用"。
     */
    static LlmClientDefault withDeadlineSeconds(String apiKey, String baseUrl, String model,
                                                int maxTokens, int deadlineSeconds) {
        var client = new LlmClientDefault(apiKey, baseUrl, null, model, maxTokens, false, 0);
        client.deadlineSeconds = deadlineSeconds;
        return client;
    }

    LlmClientDefault(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens, boolean thinking, int contextWindowTokens
    ) {
        this.contextWindowTokens = contextWindowTokens;
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.backupUrl = backupUrl;
        this.backupClient = backupUrl == null || backupUrl.isBlank()
            ? null
            : new LlmClientDefault(apiKey, backupUrl, null, model, maxTokens,
                thinking, contextWindowTokens);
        this.model = model;
        this.maxTokens = maxTokens;
        this.thinking = thinking;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        try {
            return call(buildBody(systemPrompt, userMessage));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LlmApiException.interrupted("LLM request interrupted", e);
        }
    }

    /**
     * 单轮调用 —— 只做"这一轮模型要什么"，不执行工具、不循环。
     *
     * <p>返回原始响应对象：{@code content} 与 {@code tool_calls} 的原文都要原样保留，
     * 因为 tool_calls 会被上层回灌进下一轮请求，重建会丢字段（并行调用的 index/id 尤其脆弱）。
     */
    @Override
    public JsonObject chatTurn(
        List<Map<String, Object>> messages,
        List<Tool> tools
    ) throws IOException, InterruptedException {
        try {
            var resp = callRaw(buildBodyWithTools(messages, tools));
            return resp.raw() != null ? resp.raw() : JsonUtils.parseObject("{}");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LlmApiException.interrupted("LLM request interrupted", e);
        }
    }

    @Override
    public LlmTurnResult chatTurnResult(
            List<Map<String, Object>> messages,
            List<Tool> tools) throws IOException, InterruptedException {
        try {
            var resp = callRawForTurn(buildBodyWithTools(messages, tools));
            if (resp.finishReason() == null || resp.finishReason().isBlank()) {
                throw LlmApiException.protocol("LLM response missing finish_reason");
            }
            return new LlmTurnResult(
                resp.raw() != null ? resp.raw() : JsonUtils.parseObject("{}"),
                resp.finishReason(),
                resp.usage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LlmApiException.interrupted("LLM request interrupted", e);
        }
    }

    /**
     * **流式**单轮 —— POST `stream:true`，逐行读 SSE，正文增量即时回调。
     *
     * <p><b>三条必须做对的事</b>：
     * <ol>
     *   <li><b>仍占用全局并发信号量</b>：流式不等于"不花钱"，而且流式连接活得更久 ——
     *       不占信号量会让"并发上限"在高负载下失效</li>
     *   <li><b>正文增量只做回调，不做拼接状态</b>：拼接交给 {@link LlmStreamParser}，
     *       回调只是"顺便告诉外面" —— 这样解析逻辑只有一份，可离线测</li>
     *   <li><b>不重试</b>：一旦开始吐字，重试会产生重复内容。失败就把异常抛给上层</li>
     * </ol>
     */
    @Override
    public JsonObject chatStructuredStream(String systemPrompt, String userMessage,
                                           java.util.function.Consumer<String> onDelta)
            throws IOException, InterruptedException {
        var messages = List.<Map<String, Object>>of(
            Map.of("role", "system", "content", systemPrompt),
            Map.of("role", "user", "content", userMessage));
        var turn = chatTurnStream(messages, List.of(), onDelta);
        return parseJsonSafely(turn.text());
    }

    @Override
    public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
            List<Map<String, Object>> messages,
            List<Tool> tools,
            java.util.function.Consumer<String> onContentDelta) throws IOException {
        // 在已有 body 上追加 stream:true（不重写构建逻辑，避免两条路径漂移）
        String built = buildBodyWithTools(messages, tools).trim();
        // include_usage：不加这个，上游最后一帧不回 usage，缓存命中率就没数据源
        final String streamBody = built.endsWith("}")
            ? built.substring(0, built.length() - 1)
                + ",\"stream\":true,\"stream_options\":{\"include_usage\":true}}"
            : built;

        var streamPermit = acquirePermit();
        if (streamPermit == null) {
            throw new IOException("LLM 并发槽位等待超时（" + acquireTimeoutSeconds
                + "s）：上游占用未释放，本次流式请求未发出");
        }
        try {
            var req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/chat/completions"))
                .header("Content-Type", "application/json")
                .header("Authorization", authorization())
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(deadlineSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(streamBody))
                .build();

            HttpResponse<java.util.stream.Stream<String>> resp;
            try {
                resp = http.sendAsync(req, HttpResponse.BodyHandlers.ofLines())
                    .orTimeout(deadlineSeconds, java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            } catch (java.util.concurrent.CompletionException ce) {
                var cause = ce.getCause() != null ? ce.getCause() : ce;
                if (cause instanceof InterruptedException || isInterruption(cause)) {
                    Thread.currentThread().interrupt();
                    throw LlmApiException.interrupted("LLM 流式请求被中断", cause);
                }
                if (cause instanceof java.util.concurrent.TimeoutException) {
                    throw LlmApiException.network("LLM stream response headers timed out ("
                        + deadlineSeconds + "s)", cause);
                }
                if (cause instanceof IOException ioe) {
                    throw LlmApiException.network("LLM stream request failed: " + cause, ioe);
                }
                throw LlmApiException.network("LLM stream request failed: " + cause, cause);
            }
            if (resp.statusCode() / 100 != 2) {
                try { resp.body().close(); } catch (RuntimeException ignored) { }
                throw LlmApiException.http(resp.statusCode(), "stream request failed");
            }
            String contentType = resp.headers().firstValue("Content-Type").orElse("")
                .toLowerCase(java.util.Locale.ROOT);
            if (contentType.contains("application/json")) {
                try { resp.body().close(); } catch (RuntimeException ignored) { }
                throw LlmApiException.stream(
                    "stream endpoint returned JSON instead of text/event-stream");
            }

            var parser = new LlmStreamParser();
            long t0 = System.currentTimeMillis();
            long firstTokenMs = -1;
            JsonObject usageObj = null;
            var timedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            var watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                r -> {
                    var t = new Thread(r, "llm-stream-deadline");
                    t.setDaemon(true);
                    return t;
                });
            try (var lines = resp.body()) {
                // HttpRequest.timeout 只管到响应头；流式 body 可能在中途永久卡住。
                // 用 watchdog 关闭 body，让读取线程拿到 IOException，而不是无限等待。
                var timeoutTask = watchdog.schedule(() -> {
                    timedOut.set(true);
                    try { lines.close(); } catch (RuntimeException ignored) { }
                }, deadlineSeconds, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    var it = lines.iterator();
                    while (it.hasNext()) {
                        // 线程中断是取消，不是上游故障：不能落到下面的 NETWORK 分支，
                        // 更不能再回退/重问一次。逐行检查让"边吐字边取消"有一个安全点。
                        if (Thread.currentThread().isInterrupted()) {
                            throw LlmApiException.interrupted("LLM stream cancelled", null);
                        }
                        String before = parser.contentSoFar();
                        boolean done = parser.acceptLine(it.next());
                        String after = parser.contentSoFar();
                        // 只交**新增**部分：外部拿到的是增量，不是累积快照
                        if (after.length() > before.length()) {
                            if (firstTokenMs < 0) firstTokenMs = System.currentTimeMillis() - t0;
                            if (onContentDelta != null) {
                                try {
                                    onContentDelta.accept(after.substring(before.length()));
                                } catch (RuntimeException consumerFailure) {
                                    // 下游写 SSE 失败（客户端断开）不能被当成"上游流断了"
                                    // 而继续读；也不能在已吐字后回退重问。
                                    throw LlmApiException.interrupted(
                                        "LLM stream consumer failed after partial content",
                                        consumerFailure);
                                }
                            }
                        }
                        if (done) break;
                    }
                } catch (RuntimeException e) {
                    Throwable cause = e.getCause() instanceof IOException
                        ? e.getCause() : e;
                    if (isInterruption(cause)) {
                        Thread.currentThread().interrupt();
                        throw LlmApiException.interrupted(
                            "LLM stream interrupted", cause);
                    }
                    if (parser.malformedResponse()) {
                        throw LlmApiException.protocol(
                            "LLM stream contained malformed tool_calls/frame shape");
                    }
                    // finish_reason 已经到达：正文/工具调用已经完整，尾部 usage/[DONE]
                    // 读取失败只是传输尾巴断了。不能把一条完整回复改判成 INTERRUPTED，
                    // 否则流式和非流式对同一个完整响应会给出不同结果。
                    if (cause instanceof IOException
                            && parser.finishReason() != null
                            && !parser.finishReason().isBlank()) {
                        LOG.warn("LLM stream tail failed after finish_reason={} — "
                            + "returning complete reply: {}", parser.finishReason(),
                            cause.toString());
                    } else if (timedOut.get()) {
                        throw LlmApiException.network("LLM stream body timed out ("
                            + deadlineSeconds + "s)", cause);
                    } else {
                        throw parser.hasPayload()
                            ? LlmApiException.interrupted(
                                "LLM stream interrupted after partial content", cause)
                            : LlmApiException.network(
                                "LLM stream read failed: " + cause.getMessage(), cause);
                    }
                } finally {
                    timeoutTask.cancel(false);
                }
            } finally {
                watchdog.shutdownNow();
            }

            if (Thread.currentThread().isInterrupted()) {
                throw LlmApiException.interrupted("LLM stream cancelled", null);
            }
            if (parser.malformedResponse()) {
                throw LlmApiException.protocol(
                    "LLM stream contained malformed tool_calls/frame shape");
            }
            // 没有 finish_reason 且没有 [DONE]：连接提前结束，不能伪装成正常回复。
            if ((parser.finishReason() == null || parser.finishReason().isBlank())) {
                if (parser.done()) {
                    throw LlmApiException.protocol(
                        "LLM stream ended with [DONE] but no finish_reason");
                }
                if (!parser.hasPayload()) {
                    // 200 + 空流 = 连接在首帧前就断了，没有可重放的内容。
                    // 非流式同形态是可重试的传输失败，这里也不能记成"已吐字后中断"。
                    throw LlmApiException.network(
                        "LLM stream ended before any content/finish_reason", null);
                }
                throw LlmApiException.interrupted(
                    "LLM stream ended before finish_reason/[DONE]", null);
            }
            // usage 通常在流的最后一帧（`stream_options.include_usage`）；解析器若拿到就记
            try {
                usageObj = parser.usage();
                LlmUsageTracker.recordFromUsage(model, usageObj, firstTokenMs);
            } catch (RuntimeException ignored) {
                // 计量绝不打断请求
            }
            return parser.toReply();
        } finally {
            streamPermit.release();
        }
    }

    // ═══════════════════════════════════════════════════════════
    // 私有 — HTTP 调用 / JSON 解析
    // ═══════════════════════════════════════════════════════════

    private JsonObject call(String body) throws IOException, InterruptedException {
        String content = callForContent(body);
        if (looksLikeRefusal(content) && backupClient != null) {
            // 供应商内容策略拒答不是网络故障，callRaw 的 URL failover 不会触发；
            // 这里换到备份网关再试一次，避免“政策维度直接缺失”。
            LOG.warn("LLM primary {} refused, trying backup client {}", baseUrl, backupUrl);
            content = backupClient.callForContent(body);
        }
        if (looksLikeRefusal(content)) throw new LlmRefusalException(trim(content));
        return parseJsonSafely(content);
    }

    /**
     * 这是不是一句**拒答**而不是 JSON。
     *
     * <p>判据刻意收窄：只认供应商明确说"拒绝/高风险/无法协助"的那几种说法。
     * 放宽到"任何非 JSON 文本"会把格式错误也说成拒答 —— 那会掩盖真正要修的 bug。
     */
    static boolean looksLikeRefusal(String content) {
        if (content == null || content.isBlank()) return false;
        String head = content.strip();
        if (head.startsWith("{")) return false;          // 以 JSON 开头的不是拒答
        String low = head.toLowerCase(java.util.Locale.ROOT);
        for (String marker : new String[]{
                "was rejected", "high risk", "rejected because",
                "cannot assist", "can't assist", "unable to assist", "can't help with",
                "无法协助", "不能提供", "抱歉，我无法"}) {
            if (low.contains(marker)) return true;
        }
        return false;
    }

    private static String trim(String content) {
        String s = content.strip();
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    /**
     * 调用一次并取回 content，空内容（推理模型偶发 finish=stop 但无正文）时
     * 带退避重试最多 3 次。仅重试"空内容"——真实 API 错误（401/400/429/5xx）
     * 直接抛出。
     *
     * <p><b>截断感知重试</b>：空正文伴随 {@code finish_reason=length}（推理把 token
     * 预算吃满）时，重发请求把 {@code max_tokens} 翻倍，而不是原样重放——原样重放
     * 每次都只是再赌一次"这轮推理短一点"，实测 600519 的 PM 终判连赌 3 轮、
     * 单节点耗时 292s（2026-10-13）。抬升后的请求若不被网关接受（如 400），
     * 自动退回原始预算再试，不劣于旧行为。
     */
    private String callForContent(String body) throws IOException, InterruptedException {
        IOException last = null;
        int budget = maxTokens;
        String current = body;
        boolean escalated = false;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                var resp = callRaw(current);
                String content = resp.getString("content");
                String finish = resp.finishReason();
                if ("length".equals(finish)) {
                    // **截断**：模型把正文截在字符串中段。以前这里只在"正文为空"时才抬预算，
                    // 于是"半截 JSON"（更常见的形态）直接落到解析失败、且**不重试** ——
                    // 用截断桩实跑（2026-11-11）看到的正是：一次调用、一个维度没了，
                    // 而抬预算这套机制本来就是为它准备的。
                    if (attempt < 3 && budget < TRUNCATION_RETRY_MAX_TOKENS) {
                        budget = Math.min(budget * 2, TRUNCATION_RETRY_MAX_TOKENS);
                        current = withMaxTokens(body, budget);
                        escalated = true;
                        LOG.warn("LLM truncated (finish=length{}) — retrying with max_tokens={} (attempt {}/3)",
                            content == null || content.isBlank() ? ", empty" : ", partial",
                            budget, attempt);
                        continue;
                    }
                    // 预算到顶仍截断：如实抛，让上层按"截断"而不是"格式坏了"记录
                    throw new IOException("LLM output truncated (finish=length, max_tokens="
                        + budget + ")");
                }
                if (content == null || content.isBlank()) {
                    throw new IOException("LLM returned empty content (finish="
                        + (finish != null ? finish : "?") + ")");
                }
                return content;
            } catch (IOException e) {
                String msg = e.getMessage() != null ? e.getMessage() : "";
                if (e instanceof LlmApiException api && !api.retryable()) {
                    throw e;
                }
                if (e instanceof LlmApiException api && api.retryable() && attempt < 3) {
                    long waitMs = api.retryAfterMs() != null ? api.retryAfterMs() : 1000L * attempt;
                    LOG.warn("LLM {} (HTTP {}) attempt {}/3 — retrying in {}ms",
                        api.kind(), api.status(), attempt, waitMs);
                    Thread.sleep(waitMs);
                    continue;
                }
                if (!msg.contains("empty content")) {
                    // 抬升预算后的请求可能不被网关接受（max_tokens 超上限 → 400）：
                    // 退回原始预算再试一次，别把"本可成功的调用"变成硬失败。
                    if (escalated && attempt < 3) {
                        LOG.warn("escalated request rejected ({}), falling back to max_tokens={}",
                            msg, maxTokens);
                        current = body;
                        escalated = false;
                        budget = maxTokens;
                        continue;
                    }
                    throw e;
                }
                last = e;
                if (attempt < 3) {
                    if (msg.contains("finish=length") && budget < TRUNCATION_RETRY_MAX_TOKENS) {
                        budget = Math.min(budget * 2, TRUNCATION_RETRY_MAX_TOKENS);
                        current = withMaxTokens(body, budget);
                        escalated = true;
                        LOG.warn("LLM truncated (finish=length, empty content) — "
                            + "retrying with max_tokens={} (attempt {}/3)", budget, attempt);
                    } else {
                        LOG.warn("LLM empty content (attempt {}/3), retrying in {}ms",
                            attempt, 1500L * attempt);
                        Thread.sleep(1500L * attempt);
                    }
                }
            }
        }
        throw last;
    }

    /**
     * Agent 回合使用的非流式重试：空正文和可重试 HTTP/传输错误最多重试 3 次。
     *
     * <p>与 {@link #chatStructured} 的 {@code callForContent} 保持同一原则，但保留
     * 最后一次响应的 finish_reason/usage，供 {@link LlmTurnResult} 精确映射。
     * 一旦拿到正文或工具调用就返回；已开始向调用方吐内容的重试不在这里发生。
     */
    private Message callRawForTurn(String body) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                var message = callRaw(body);
                if (usableTurn(message)) return message;
                last = new IOException("LLM returned empty content (finish="
                    + (message.finishReason() == null ? "?" : message.finishReason()) + ")");
            } catch (IOException e) {
                if (e instanceof LlmApiException api && !api.retryable()) throw e;
                last = e;
            }
            if (attempt < 3) {
                long waitMs = last instanceof LlmApiException api && api.retryAfterMs() != null
                    ? api.retryAfterMs() : 500L * attempt;
                LOG.warn("LLM turn retry (attempt {}/3) after {} — waiting {}ms",
                    attempt, last.getMessage(), waitMs);
                Thread.sleep(waitMs);
            }
        }
        if (last instanceof LlmApiException api) throw api;
        throw LlmApiException.protocol("LLM returned empty content after retries: "
            + (last == null ? "unknown" : last.getMessage()));
    }

    private static boolean usableTurn(Message message) {
        if (message == null || message.raw() == null) return false;
        String content = message.raw().getString("content");
        if (content != null && !content.isBlank()) return true;
        // 不用 getArray：字段存在但类型不对时它会抛 IllegalArgumentException，
        // 让重试层误以为调用没返回。形状错误交给协议映射层报 PROTOCOL。
        Object rawCalls = message.raw().get("tool_calls");
        if (rawCalls == null) return false;
        if (rawCalls instanceof JsonArray calls) return !calls.isEmpty();
        return true;
    }

    /** 按新的 max_tokens 重建请求体 — 截断重试抬升预算用，其余字段原样保留。 */
    private String withMaxTokens(String body, int tokens) {
        try {
            JsonObject obj = JsonUtils.parseObject(body);
            obj.put("max_tokens", tokens);
            return JsonUtils.toJson(obj);
        } catch (RuntimeException e) {
            LOG.warn("rebuild body with max_tokens={} failed: {}", tokens, e.getMessage());
            return body;   // 重建失败 → 退回原样重放（旧行为）
        }
    }

    /**
     * 等一个全局并发槽位，**有上限**。
     *
     * @return false = 等满了上限也没拿到（调用方负责把这件事说出来）
     */
    private java.util.concurrent.Semaphore acquirePermit() throws IOException {
        var sem = GLOBAL_CONCURRENCY;
        try {
            return sem.tryAcquire(acquireTimeoutSeconds,
                java.util.concurrent.TimeUnit.SECONDS) ? sem : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw LlmApiException.interrupted("LLM 并发槽位等待被中断", e);
        }
    }

    private Message callRaw(String body) throws IOException, InterruptedException {
        var permit = acquirePermit();
        if (permit == null) {
            throw new IOException("LLM 并发槽位等待超时（" + acquireTimeoutSeconds
                + "s）：上游占用未释放，本次请求未发出");
        }
        try {
            try {
                return callRawAt(baseUrl, body);
            } catch (IOException primary) {
                if (primary instanceof LlmApiException api && !api.retryable()) throw primary;
                // 连接级失败（超时/半死连接/IO 中断）→ 先重建 client 丢掉连接池里的
                // 坏连接，再走备份网关。不做这步，重试仍从同一坏池取连接，表现为
                // "每次重试都挂满 deadline"（2026-10-15 实测）。
                if (isConnectionLevel(primary)) rebuildClient();
                // 故障转移：主网关失败（网络/超时/5xx/429）→ 备份网关重试一次。
                // 修复：LLM_BACKUP_URL 此前只存不用（文档宣称的故障转移从未生效）。
                if (backupUrl == null || backupUrl.isBlank()) throw primary;
                LOG.warn("LLM primary {} failed ({}), failing over to backup {}",
                    baseUrl, primary.getMessage(), backupUrl);
                try {
                    return callRawAt(backupUrl, body);
                } catch (IOException backup) {
                    if (isConnectionLevel(backup)) rebuildClient();
                    throw backup;
                }
            }
        } finally {
            permit.release();
        }
    }

    /**
     * 这个异常是不是"线程被中断"（取消）。
     *
     * <p>JDK HttpClient 在读 body 时可能抛 {@link java.io.InterruptedIOException} /
     * {@link java.nio.channels.ClosedByInterruptException}，也可能只是留下中断位；
     * 只看 {@link InterruptedException} 会把它误判成可重试的网络故障。
     */
    private static boolean isInterruption(Throwable failure) {
        if (Thread.currentThread().isInterrupted()) return true;
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 8; depth++, t = t.getCause()) {
            if (t instanceof InterruptedException
                    || t instanceof java.io.InterruptedIOException
                    || t instanceof java.nio.channels.ClosedByInterruptException) {
                return true;
            }
        }
        return false;
    }

    /** 连接级失败（区别于 API 返回非 200）— 这类失败重建 client 才有意义。 */
    private static boolean isConnectionLevel(IOException e) {
        String m = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
        return m.contains("deadline exceeded") || m.contains("timed out")
            || m.contains("timeout") || m.contains("connection") || m.contains("reset")
            || m.contains("closed") || m.contains("i/o");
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
        try { http.shutdownNow(); } catch (Exception ignored) {}
        http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
        LOG.warn("LLM HttpClient rebuilt — dropped stale pooled connections");
    }

    /** 对指定网关执行一次 /chat/completions 调用。 */
    /** 所有 profile 都使用 Agent 自己配置的 provider key。 */
    private String authorization() {
        if (apiKey == null || apiKey.isBlank()) return "";
        return "Bearer " + apiKey;
    }

    private Message callRawAt(String gatewayUrl, String body) throws IOException, InterruptedException {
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
        try {
            resp = http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .orTimeout(deadlineSeconds, java.util.concurrent.TimeUnit.SECONDS)
                .join();
        } catch (java.util.concurrent.CompletionException ce) {
            Throwable cause = ce.getCause() != null ? ce.getCause() : ce;
            if (cause instanceof InterruptedException || isInterruption(cause)) {
                Thread.currentThread().interrupt();
                throw LlmApiException.interrupted("LLM request interrupted", cause);
            }
            if (cause instanceof java.util.concurrent.TimeoutException) {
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
                com.jujin.agent.assess.core.ModelVersion.observe(model, gatewayUrl,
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
        return new Message(msg, finish, json.getObject("usage"));
    }

    private static JsonObject parseJsonSafely(String content) {
        if (content == null || content.isBlank()) return JsonUtils.parseObject("{}");
        String raw = content.strip();
        if (raw.startsWith("```")) {
            int nl = raw.indexOf('\n');
            if (nl > 0) raw = raw.substring(nl);
            int end = raw.lastIndexOf("```");
            if (end > 0) raw = raw.substring(0, end);
            raw = raw.strip();
        }
        try {
            return JsonUtils.parseObject(raw);
        } catch (Exception e) {
            try {
                raw = sanitizeJsonStrings(raw);
                return JsonUtils.parseObject(raw);
            } catch (Exception e2) {
                LOG.warn("parseJsonSafely both attempts failed rawLen={} firstErr={} secondErr={} rawHead={} rawTail={}",
                    content.length(), e.getMessage(), e2.getMessage(),
                    content.substring(0, Math.min(500, content.length())),
                    content.substring(Math.max(0, content.length() - 200)));
                return JsonUtils.parseObject("{}");
            }
        }
    }

    private static String sanitizeJsonStrings(String json) {
        StringBuilder out = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && (i == 0 || json.charAt(i - 1) != '\\')) {
                if (inString) {
                    int peek = i + 1;
                    while (peek < json.length() && Character.isWhitespace(json.charAt(peek))) peek++;
                    if (peek < json.length()) {
                        char after = json.charAt(peek);
                        if (after == ':' || after == ',' || after == '}' || after == ']') {
                            inString = false;
                            out.append(c);
                        } else {
                            out.append("\\\"");
                        }
                    } else {
                        out.append("\\\"");
                    }
                } else {
                    inString = true;
                    out.append(c);
                }
            } else if (inString && c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                if (next == '"' || next == '\\' || next == '/' || next == 'b' || next == 'f' ||
                    next == 'n' || next == 'r' || next == 't' || next == 'u') {
                    out.append('\\').append(next);
                } else {
                    out.append(next);
                }
                i++;
            } else if (inString && c < 0x20) {
                out.append(c == '\n' ? "\\n" : c == '\r' ? "\\r" : c == '\t' ? "\\t" : "");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private record Message(JsonObject raw, String finishReason, JsonObject usage) {
        String getString(String key) { return raw != null ? raw.getString(key) : null; }
    }

    private static List<ToolCall> extractToolCalls(Message msg) {
        var calls = new ArrayList<ToolCall>();
        JsonArray arr = msg.raw().getArray("tool_calls");
        if (arr == null) return calls;
        for (int i = 0; i < arr.size(); i++) {
            JsonObject tc = arr.getObject(i);
            if (tc == null) continue;
            String id = tc.getString("id");
            JsonObject fn = tc.getObject("function");
            if (fn == null) continue;
            String name = fn.getString("name");
            String argsStr = fn.getString("arguments");
            JsonObject args = argsStr != null ? JsonUtils.parseObject(argsStr) : JsonUtils.parseObject("{}");
            calls.add(new ToolCall(id, name, args));
        }
        return calls;
    }

    private String buildBody(String systemPrompt, String userMessage) {
        return buildBodyWithTools(List.of(
            Map.of("role", "system", "content", systemPrompt),
            Map.of("role", "user", "content", userMessage)), null);
    }

    /** 组装 /chat/completions body — tools 为 null 时走 json_object 结构化输出。 */
    private String buildBodyWithTools(List<Map<String, Object>> messages, List<Tool> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            var toolDefs = new ArrayList<Map<String, Object>>();
            for (var t : tools) {
                toolDefs.add(Map.of("type", "function", "function",
                    Map.of("name", t.name(), "description", t.description(), "parameters", t.parameters())));
            }
            body.put("tools", toolDefs);
        } else {
            body.put("response_format", Map.of("type", "json_object"));
        }
        if (thinking) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", 0.3);
        }
        body.put("max_tokens", maxTokens);
        try {
            return JsonUtils.toJson(body);
        } catch (RuntimeException e) {
            LOG.warn("buildBody stringify failed model={} msgCount={} msg0Len={} error={}",
                model, messages.size(),
                !messages.isEmpty() ? String.valueOf(messages.get(0).get("content")).length() : 0,
                e.toString());
            throw e;
        }
    }

    @Override
    public String toString() {
        String masked = apiKey != null && apiKey.length() > 8 ? apiKey.substring(0, 8) + "..." : "null";
        return "LlmClientDefault{model='" + model + "', apiKey='" + masked + "'}";
    }

    // ═══════════════════════════════════════════════════════════
    // IoC 注入子类（包内可见，AnalysisModule 直接引用）
    // ═══════════════════════════════════════════════════════════

    public static final class FastLlmClient extends LlmClientDefault {

        @Inject
        FastLlmClient(
            @Symbol("${LLM_API_KEY:}") String apiKey,
            @Symbol("${LLM_BASE_URL:}") String baseUrl,
            @Symbol("${LLM_FAST_MODEL:}") String model,
            @Symbol("${LLM_BACKUP_URL:}") String backupUrl,
            @Symbol("${LLM_FAST_CONTEXT_WINDOW:0}") int contextWindow
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_FAST_MODEL,
                // 12288：flash 是混合推理模型，实测复杂输入（如 12k 字符的假设
                // 提取）reasoning 能吃满 8192 顶格 → finish=length、正文空/截断，
                // JSON 解析随之失败。上限只为 reasoning 溢出留余量，计费按实际产出。
                12288,
                false,
                contextWindow
            );
        }
    }

    public static final class DeepLlmClient extends LlmClientDefault {

        @Inject
        DeepLlmClient(
            @Symbol("${LLM_API_KEY:}") String apiKey,
            @Symbol("${LLM_BASE_URL:}") String baseUrl,
            @Symbol("${LLM_DEEP_MODEL:}") String model,
            @Symbol("${LLM_BACKUP_URL:}") String backupUrl,
            @Symbol("${LLM_DEEP_CONTEXT_WINDOW:0}") int contextWindow
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_DEEP_MODEL,
                8192,
                false,
                contextWindow
            );
        }
    }

    public static final class ThinkingLlmClient extends LlmClientDefault {

        @Inject
        ThinkingLlmClient(
            @Symbol("${LLM_API_KEY:}") String apiKey,
            @Symbol("${LLM_BASE_URL:}") String baseUrl,
            @Symbol("${LLM_DEEP_MODEL:}") String model,
            @Symbol("${LLM_BACKUP_URL:}") String backupUrl,
            @Symbol("${LLM_DEEP_CONTEXT_WINDOW:0}") int contextWindow
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_DEEP_MODEL,
                // 16384：PM 终判的输入上下文可达 2 万字符（~10K prompt tokens），
                // 叠加 thinking + reasoning_effort=high，8192 会被推理整个吃满 →
                // finish_reason=length、正文为空，callForContent 只能原样重赌
                // （600519 实测单节点 292s）。与 FastLlmClient 同源教训；
                // 仍溢出时由 callForContent 的截断感知重试逐次抬升预算兜底。
                16384,
                true,
                contextWindow
            );
        }
    }
}
