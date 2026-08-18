package com.jujin.agent.analyst;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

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

    /**
     * 全局 LLM 并发上限 — 7 分析师并行 + 多请求并发 + 批量重放时防止打满上游配额
     * （429 风暴）。所有 LlmClientDefault 实例共享同一信号量。
     * 可用 {@code LLM_MAX_CONCURRENCY} 调整（默认 8），支持 sysprop / env / {@code FREEWAY_} 前缀。
     */
    private static final java.util.concurrent.Semaphore GLOBAL_CONCURRENCY = createGlobalSemaphore();

    private static java.util.concurrent.Semaphore createGlobalSemaphore() {
        int permits = 8;
        for (String key : new String[] {"LLM_MAX_CONCURRENCY", "FREEWAY_LLM_MAX_CONCURRENCY"}) {
            String v = System.getProperty(key);
            if (v == null || v.isBlank()) v = System.getenv(key);
            if (v != null && !v.isBlank()) {
                try { permits = Math.max(1, Integer.parseInt(v.strip())); break; }
                catch (NumberFormatException ignored) {}
            }
        }
        return new java.util.concurrent.Semaphore(permits, true);
    }

    private final String apiKey, baseUrl, backupUrl, model;
    private final int maxTokens;
    private final boolean thinking;
    private final HttpClient http;

    public LlmClientDefault(String apiKey, String baseUrl, String model, int maxTokens) {
        this(apiKey, baseUrl, null, model, maxTokens, false);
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
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.backupUrl = backupUrl;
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
        return call(buildBody(systemPrompt, userMessage));
    }

    @Override
    public JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<Tool> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException {
        if (tools == null || tools.isEmpty()) return chatStructured(systemPrompt, userMessage);

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.add(Map.of("role", "user", "content", userMessage));

        for (int round = 0; round < maxTurns; round++) {
            var body = buildBodyWithTools(messages, tools);
            var resp = callRaw(body);
            var toolCalls = extractToolCalls(resp);
            if (toolCalls.isEmpty()) {
                String content = resp.getString("content");
                if (content != null && !content.isBlank()) {
                    JsonObject r = parseJsonSafely(content);
                    if (!r.isEmpty()) return r;
                    return JsonUtils.parseObject("{\"reply\":" + JsonUtils.stringify(content) + "}");
                }
                break;
            }
            var asstMsg = new LinkedHashMap<String, Object>();
            asstMsg.put("role", "assistant");
            asstMsg.put("tool_calls", resp.raw().get("tool_calls"));
            messages.add(asstMsg);
            for (var tc : toolCalls) {
                String result;
                try {
                    result = executor.execute(tc.name(), tc.args());
                } catch (Exception e) {
                    result = "Error: " + e.getMessage();
                }
                messages.add(Map.of("role", "tool", "tool_call_id", tc.id(), "content", result != null ? result : ""));
            }
        }
        messages.add(Map.of("role", "user", "content",
            "Now respond directly to the user. If you called tools, summarize the result. Keep it brief and in Chinese."));
        var body = buildBodyFinal(messages);
        String content = callForContent(body);
        JsonObject r = parseJsonSafely(content);
        if (r.isEmpty() && !content.isBlank()) {
            return JsonUtils.parseObject("{\"reply\":" + JsonUtils.stringify(content) + "}");
        }
        return r;
    }

    // ═══════════════════════════════════════════════════════════
    // 私有 — HTTP 调用 / JSON 解析
    // ═══════════════════════════════════════════════════════════

    private JsonObject call(String body) throws IOException, InterruptedException {
        return parseJsonSafely(callForContent(body));
    }

    /**
     * 调用一次并取回 content，空内容（推理模型偶发 finish=stop 但无正文）时
     * 带退避重试最多 3 次。仅重试"空内容"——真实 API 错误（401/400/429/5xx）
     * 直接抛出。
     */
    private String callForContent(String body) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                var resp = callRaw(body);
                String content = resp.getString("content");
                if (content == null || content.isBlank()) {
                    throw new IOException("LLM returned empty content");
                }
                return content;
            } catch (IOException e) {
                String msg = e.getMessage() != null ? e.getMessage() : "";
                if (!msg.contains("empty content")) throw e;
                last = e;
                if (attempt < 3) {
                    LOG.warn("LLM empty content (attempt {}/3), retrying in {}ms", attempt, 1500L * attempt);
                    Thread.sleep(1500L * attempt);
                }
            }
        }
        throw last;
    }

    private Message callRaw(String body) throws IOException, InterruptedException {
        GLOBAL_CONCURRENCY.acquire();
        try {
            try {
                return callRawAt(baseUrl, body);
            } catch (IOException primary) {
                // 故障转移：主网关失败（网络/超时/5xx/429）→ 备份网关重试一次。
                // 修复：LLM_BACKUP_URL 此前只存不用（文档宣称的故障转移从未生效）。
                if (backupUrl == null || backupUrl.isBlank()) throw primary;
                LOG.warn("LLM primary {} failed ({}), failing over to backup {}",
                    baseUrl, primary.getMessage(), backupUrl);
                return callRawAt(backupUrl, body);
            }
        } finally {
            GLOBAL_CONCURRENCY.release();
        }
    }

    /** 对指定网关执行一次 /chat/completions 调用。 */
    private Message callRawAt(String gatewayUrl, String body) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(gatewayUrl + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .timeout(Duration.ofSeconds(120))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) throw new IOException(
            "LLM API error " + resp.statusCode() + ": " + resp.body().substring(0, Math.min(500, resp.body().length())));
        JsonObject json = JsonUtils.parseObject(resp.body());
        JsonArray choices = json != null ? json.getArray("choices") : null;
        if (choices == null || choices.isEmpty()) throw new IOException("LLM returned empty choices");
        JsonObject choice0 = choices.getObject(0);
        JsonObject msg = choice0.getObject("message");
        if (msg == null) throw new IOException("LLM response missing message");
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
        return new Message(msg);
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

    private record Message(JsonObject raw) {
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

    private String buildBodyFinal(List<Map<String, Object>> messages) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("response_format", Map.of("type", "json_object"));
        if (thinking) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", 0.3);
        }
        body.put("max_tokens", maxTokens);
        return JsonUtils.stringify(body);
    }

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
            return JsonUtils.stringify(body);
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
            @Value("${LLM_API_KEY:}") String apiKey,
            @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
            @Value("${LLM_FAST_MODEL:deepseek-v4-flash}") String model,
            @Value("${LLM_BACKUP_URL:}") String backupUrl
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_FAST_MODEL,
                4096
            );
        }
    }

    public static final class DeepLlmClient extends LlmClientDefault {

        @Inject
        DeepLlmClient(
            @Value("${LLM_API_KEY:}") String apiKey,
            @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
            @Value("${LLM_DEEP_MODEL:deepseek-v4-pro}") String model,
            @Value("${LLM_BACKUP_URL:}") String backupUrl
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_DEEP_MODEL,
                8192
            );
        }
    }

    public static final class ThinkingLlmClient extends LlmClientDefault {

        @Inject
        ThinkingLlmClient(
            @Value("${LLM_API_KEY:}") String apiKey,
            @Value("${LLM_BASE_URL:https://api.deepseek.com/v1}") String baseUrl,
            @Value("${LLM_DEEP_MODEL:deepseek-v4-pro}") String model,
            @Value("${LLM_BACKUP_URL:}") String backupUrl
        ) {
            super(
                apiKey,
                !baseUrl.isBlank() ? baseUrl : DEFAULT_BASE_URL,
                backupUrl,
                !model.isBlank() ? model : DEFAULT_DEEP_MODEL,
                8192,
                true
            );
        }
    }
}
