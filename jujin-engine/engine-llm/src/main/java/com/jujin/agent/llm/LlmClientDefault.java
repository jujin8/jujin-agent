package com.jujin.agent.llm;


import com.jujin.agent.runtime.event.LlmStreamParser;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认 LLM 客户端 — 通过 HTTP 调用 DeepSeek/OpenAI 兼容 API。
 *
 * <p>这里是 facade：对外只暴露 {@link LlmClient} 的会话方法，内部把一件事拆成四件：
 * 请求体形状（{@link LlmRequestBuilder}）、发送与网关故障转移（{@link LlmHttpTransport}）、
 * 重试与截断抬预算（{@link LlmRetryPolicy}）、正文解析与拒答识别（{@link LlmResponseParser}）。
 * 拆开之前这些都挤在一个一千行的类里，改重试要翻过整条 HTTP 路径才能确认上下文。
 *
 * <p>字段仍是不可变配置 + 两个协作对象；{@code backupClient} 只在"HTTP 200 但内容拒答"
 * 时使用（拒答不是 IOException，走不到传输层的连接级故障转移）。
 *
 * @see LlmClient
 */
public class LlmClientDefault implements LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(LlmClientDefault.class);

    /** LLM 默认值常量 — @Value 与构造体 fallback 共用，避免双份漂移。 */
    public static final String DEFAULT_BASE_URL = "https://api.deepseek.com/v1";
    public static final String DEFAULT_FAST_MODEL = "deepseek-v4-flash";
    public static final String DEFAULT_DEEP_MODEL = "deepseek-v4-pro";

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
    /** 只在启动钩子里替换一次；acquire/release 都拿同一个引用（见 LlmHttpTransport#acquirePermit）。 */
    private static volatile java.util.concurrent.Semaphore GLOBAL_CONCURRENCY =
        new java.util.concurrent.Semaphore(DEFAULT_MAX_CONCURRENCY, true);

    /**
     * keep-alive 空闲超时（秒）— JDK HttpClient 连接池属性，必须在任何 HttpClient
     * 构建<b>之前</b>设置才生效。短超时让空闲连接及时关闭，从根上减少"半死连接"
     * 被复用的概率（默认 1200s 太长：诊股间隔几分钟就会踩中服务端 idle 关闭）。
     */
    private static final int KEEPALIVE_SECONDS = 30;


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
        return transport.baseUrl();
    }

    @Override
    public long contextWindowTokens() {
        return contextWindowTokens;
    }

    /** 当前生效的模型（router 用来比较账户配置）。 */
    String configuredModel() { return model; }

    /** 当前生效的主网关（router 用来比较账户配置）。 */
    String configuredBaseUrl() { return transport.baseUrl(); }

    /** 当前生效的备用网关；没有返回空串。 */
    String configuredBackupUrl() { return transport.backupUrl() == null ? "" : transport.backupUrl(); }

    /**
     * 同档、同 key 解析规则，只换网关与模型 —— router 建账户生效客户端用。
     *
     * <p>必须保留 credentials：否则主网关用账户 key、备用网关却退回全局 key。
     */
    LlmClientDefault withConfig(String baseUrl, String backupUrl, String model) {
        return new LlmClientDefault(apiKey, baseUrl, backupUrl, model, maxTokens, thinking,
            contextWindowTokens, credentials);
    }

    /** 账户生效 endpoint 是否与当前配置一致（一致就不必建新客户端）。 */
    boolean matches(LlmEndpoint endpoint) {
        if (endpoint == null) return false;
        return eq(transport.baseUrl(), endpoint.baseUrl())
            && eq(configuredBackupUrl(), nz(endpoint.backupUrl()))
            && eq(model, endpoint.model());
    }

    /** 关闭底层连接池（router 淘汰空闲客户端用）。 */
    void close() {
        try {
            transport.close();
        } finally {
            if (backupClient != null) backupClient.close();
        }
    }

    private static boolean eq(String a, String b) {
        return (a == null ? "" : a).equals(b == null ? "" : b);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    @Override
    public LlmHealth health() {
        return transport.health();
    }

    private final String apiKey, model;
    /** HTTP 传输层：连接池、鉴权、并发槽位、主备网关故障转移。 */
    private final LlmHttpTransport transport;
    /**
     * 备份网关客户端（同一 key/model，指向备份 URL）。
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
    /** 账户密钥解析；与 transport/backup client 共用（withConfig 必须保留）。 */
    private final LlmCredentialSource credentials;
    /** 请求体组装（tools/json_object、thinking、max_tokens 形状都在里面）。 */
    private final LlmRequestBuilder requests;

    /** 测试用：把等槽位的上限缩到秒级（生产走 {@link LlmHttpTransport#DEFAULT_ACQUIRE_TIMEOUT_SECONDS}）。 */
    LlmClientDefault acquireTimeoutSeconds(int seconds) {
        transport.acquireTimeoutSeconds(seconds);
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
        client.transport.deadlineSeconds(deadlineSeconds);
        return client;
    }

    LlmClientDefault(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens, boolean thinking, int contextWindowTokens
    ) {
        this(apiKey, baseUrl, backupUrl, model, maxTokens, thinking, contextWindowTokens, null);
    }

    LlmClientDefault(
        String apiKey, String baseUrl, String backupUrl,
        String model, int maxTokens, boolean thinking, int contextWindowTokens,
        LlmCredentialSource credentials
    ) {
        this.contextWindowTokens = contextWindowTokens;
        this.apiKey = apiKey;
        this.model = model;
        this.maxTokens = maxTokens;
        this.thinking = thinking;
        this.credentials = credentials;
        this.requests = new LlmRequestBuilder(model, maxTokens, thinking);
        this.transport = new LlmHttpTransport(apiKey, baseUrl, backupUrl, model, credentials);
        // 备份网关必须共享同一份凭据解析：否则主网关用账户 key、故障转移却退回全局 key。
        this.backupClient = backupUrl == null || backupUrl.isBlank()
            ? null
            : new LlmClientDefault(apiKey, backupUrl, null, model, maxTokens,
                thinking, contextWindowTokens, credentials);
    }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        try {
            return call(requests.build(systemPrompt, userMessage));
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
            var resp = transport.call(requests.buildWithTools(messages, tools));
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
            var resp = callRawForTurn(requests.buildWithTools(messages, tools));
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
        return LlmResponseParser.parseJsonSafely(turn.text());
    }

    @Override
    public com.jujin.agent.runtime.core.AgentReply chatTurnStream(
            List<Map<String, Object>> messages,
            List<Tool> tools,
            java.util.function.Consumer<String> onContentDelta) throws IOException {
        // 在已有 body 上追加 stream:true / include_usage（形状逻辑在 LlmRequestBuilder，避免两条路径漂移）
        final String streamBody = LlmRequestBuilder.withStreamUsage(
            requests.buildWithTools(messages, tools).trim());

        var streamPermit = transport.acquirePermit();
        if (streamPermit == null) {
            throw new IOException("LLM 并发槽位等待超时（" + transport.acquireTimeoutSeconds()
                + "s）：上游占用未释放，本次流式请求未发出");
        }
        try {
            var req = HttpRequest.newBuilder()
                .uri(URI.create(transport.endpoint("/chat/completions")))
                .header("Content-Type", "application/json")
                .header("Authorization", transport.authorization())
                .header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(transport.deadlineSeconds()))
                .POST(HttpRequest.BodyPublishers.ofString(streamBody))
                .build();

            HttpResponse<java.util.stream.Stream<String>> resp;
            var rawFuture = transport.http().sendAsync(req, HttpResponse.BodyHandlers.ofLines());
            var headersTimedOut = new java.util.concurrent.atomic.AtomicBoolean(false);
            // 超时后迟到的响应也必须关闭 body 流，否则连接/读取器泄漏到 GC。
            rawFuture.whenComplete((r, err) -> {
                if (r != null && (headersTimedOut.get() || rawFuture.isCancelled())) {
                    try { r.body().close(); } catch (RuntimeException ignored) { }
                }
            });
            try {
                resp = rawFuture
                    .orTimeout(transport.deadlineSeconds(), java.util.concurrent.TimeUnit.SECONDS)
                    .join();
            } catch (java.util.concurrent.CompletionException ce) {
                var cause = ce.getCause() != null ? ce.getCause() : ce;
                if (cause instanceof InterruptedException || LlmRetryPolicy.isInterruption(cause)) {
                    rawFuture.cancel(true);
                    Thread.currentThread().interrupt();
                    throw LlmApiException.interrupted("LLM 流式请求被中断", cause);
                }
                if (cause instanceof java.util.concurrent.TimeoutException) {
                    headersTimedOut.set(true);
                    rawFuture.cancel(true);
                    if (rawFuture.isDone() && !rawFuture.isCompletedExceptionally()
                            && !rawFuture.isCancelled()) {
                        var late = rawFuture.getNow(null);
                        if (late != null) {
                            try { late.body().close(); } catch (RuntimeException ignored) { }
                        }
                    }
                    throw LlmApiException.network("LLM stream response headers timed out ("
                        + transport.deadlineSeconds() + "s)", cause);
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
                }, transport.deadlineSeconds(), java.util.concurrent.TimeUnit.SECONDS);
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
                    if (LlmRetryPolicy.isInterruption(cause)) {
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
                            + transport.deadlineSeconds() + "s)", cause);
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
            LOG.warn("LLM primary {} refused, trying backup client {}",
                transport.baseUrl(), transport.backupUrl());
            content = backupClient.callForContent(body);
        }
        if (LlmResponseParser.looksLikeRefusal(content)) {
            throw new LlmRefusalException(LlmResponseParser.refusalExcerpt(content));
        }
        return LlmResponseParser.parseJsonSafely(content);
    }

    /** 这是不是一句**拒答**而不是 JSON（实现见 {@link LlmResponseParser}）。 */
    static boolean looksLikeRefusal(String content) {
        return LlmResponseParser.looksLikeRefusal(content);
    }

    /** 结构化调用的重试（规则见 {@link LlmRetryPolicy}）。 */
    private String callForContent(String body) throws IOException, InterruptedException {
        return LlmRetryPolicy.contentAttempts(body, maxTokens, TRUNCATION_RETRY_MAX_TOKENS,
            requests, transport::call);
    }

    /** 回合调用的重试：保留最后一次 finish_reason/usage 供映射。 */
    private LlmRawMessage callRawForTurn(String body) throws IOException, InterruptedException {
        return LlmRetryPolicy.turnAttempts(transport::call, body);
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
            @Symbol("${LLM_FAST_CONTEXT_WINDOW:0}") int contextWindow,
            LlmCredentialSource credentials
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
                contextWindow,
                credentials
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
            @Symbol("${LLM_DEEP_CONTEXT_WINDOW:0}") int contextWindow,
            LlmCredentialSource credentials
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_DEEP_MODEL,
                8192,
                false,
                contextWindow,
                credentials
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
            @Symbol("${LLM_DEEP_CONTEXT_WINDOW:0}") int contextWindow,
            LlmCredentialSource credentials
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_DEEP_MODEL,
                // 16384：PM 终判的输入上下文可达 2 万字符（~10K prompt tokens），
                // 叠加 thinking + reasoning_effort=high，8192 会被推理整个吃满 →
                // finish_reason=length、正文为空，普通重试只能原样重赌
                // （600519 实测单节点 292s）。与 FastLlmClient 同源教训；
                // 仍溢出时由截断感知重试（LlmRetryPolicy）逐次抬升预算兜底。
                16384,
                true,
                contextWindow,
                credentials
            );
        }
    }
}
