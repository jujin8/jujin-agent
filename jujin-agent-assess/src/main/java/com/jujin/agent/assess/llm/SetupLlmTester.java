package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 首启向导的 LLM 连通性测试 —— **不落库、不记录 key、不返回上游响应体**。
 *
 * <p>这是 setup 的热点，几条约束都是刻意的：
 * <ul>
 *   <li>不走 {@link LlmHttpTransport}：它的 JSON mode、metrics、backup failover
 *       和“空正文=协议错误”都会干扰“网关是否可用”的判断；</li>
 *   <li>用独立 HttpClient 并禁止重定向，避免把 Authorization 带到重定向目标；</li>
 *   <li>只发最小 plain chat（不带 tools / response_format），reasoning 模型在
 *       16 tokens 下正文为空也算网关可用；</li>
 *   <li>URL 允许 loopback/私网（本地 Ollama/自建网关），但拒绝 link-local/
 *       metadata；这只解决 SSRF 面的一小部分，key 外带的边界在 handler。</li>
 * </ul>
 */
public final class SetupLlmTester {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration MODELS_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration CHAT_TIMEOUT = Duration.ofSeconds(10);
    private static final int PROBE_MAX_TOKENS = 16;
    private static final long TOTAL_BUDGET_MS = 25_000;

    private static final Set<String> BLOCKED_METADATA_HOSTS = Set.of(
        "metadata.google.internal",
        "metadata",
        "instance-data"
    );

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NEVER)
        .build();
    /** 同一账户一次只允许一个测试，避免并发烧钱/打上游。 */
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public record Check(
        String tier,
        String model,
        boolean ok,
        int httpStatus,
        long latencyMs,
        String finishReason,
        String errorKind,
        String message
    ) {}

    public record Result(boolean ok, List<Check> checks, String message) {}

    /** 同一账户已有测试在跑。 */
    public static final class BusyException extends RuntimeException {
        public BusyException() {
            super("该账户的连接测试正在进行，请稍后再试");
        }
    }

    /**
     * @param accountId 只用于单飞分桶，不发往任何地方
     * @param baseUrl   已由 handler 校验/决定；这里再做一次 URL 准入
     * @param apiKey    已由 handler 决定（显式传入或当前生效 key）
     * @param fastModel 必填
     * @param deepModel 必填
     */
    public Result test(String accountId, String baseUrl, String apiKey,
                       String fastModel, String deepModel) {
        String base = normalizeBase(baseUrl);
        validateUrl(base);
        String key = apiKey == null ? "" : apiKey.trim();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("缺少 API Key");
        }
        String fast = requireModel(fastModel, "快速模型");
        String deep = requireModel(deepModel, "深度模型");

        String bucket = accountId == null || accountId.isBlank() ? "_global" : accountId;
        if (!inFlight.add(bucket)) throw new BusyException();

        try {
            long started = System.nanoTime();
            List<Check> checks = new ArrayList<>(2);
            Check fastCheck = checkModel("fast", fast, base, key);
            checks.add(fastCheck);

            if (deep.equals(fast)) {
                checks.add(new Check("deep", deep, fastCheck.ok(), fastCheck.httpStatus(),
                    fastCheck.latencyMs(), fastCheck.finishReason(), fastCheck.errorKind(),
                    fastCheck.message()));
            } else if ("invalid_key".equals(fastCheck.errorKind())) {
                checks.add(new Check("deep", deep, false, 0, 0, null, "skipped",
                    "快速模型认证失败，未重复测试深度模型"));
            } else if (elapsedMs(started) >= TOTAL_BUDGET_MS) {
                checks.add(new Check("deep", deep, false, 0, 0, null, "timeout",
                    "测试总时长超限，深度模型未测试"));
            } else {
                checks.add(checkModel("deep", deep, base, key));
            }

            boolean ok = checks.stream().allMatch(Check::ok);
            return new Result(ok, List.copyOf(checks),
                ok ? "连接成功，模型可以正常调用" : "连接未完全通过，请按下面的原因检查");
        } finally {
            inFlight.remove(bucket);
        }
    }

    /** 供 handler 复用：去掉尾部斜杠、校验长度/协议/凭据。 */
    public static String normalizeBase(String raw) {
        String v = raw == null ? "" : raw.trim();
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        if (v.isEmpty()) throw new IllegalArgumentException("请填写网关地址");
        if (v.length() > 2048) throw new IllegalArgumentException("网关地址过长");
        URI uri;
        try {
            uri = URI.create(v);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("网关地址不合法：" + e.getMessage());
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("网关地址必须以 http:// 或 https:// 开头");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new IllegalArgumentException("网关地址不得内嵌凭据（user:pass@host）");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("网关地址缺少主机名");
        }
        return v;
    }

    /**
     * 允许 loopback/私网（本地网关），拒绝 link-local / 常见 metadata 地址。
     * 主机名解析失败交给真正的 HTTP 调用去报 UNREACHABLE，不在这里判死。
     */
    static void validateUrl(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new IllegalArgumentException("网关地址必须以 http:// 或 https:// 开头");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("网关地址缺少主机名");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new IllegalArgumentException("网关地址不得内嵌凭据（user:pass@host）");
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (BLOCKED_METADATA_HOSTS.contains(host) || host.endsWith(".metadata.google.internal")) {
            throw new IllegalArgumentException("拒绝云元数据地址");
        }
        if (isBlockedLiteral(host)) {
            throw new IllegalArgumentException("拒绝 link-local / metadata 地址");
        }
        try {
            for (InetAddress addr : InetAddress.getAllByName(host)) {
                if (addr.isLinkLocalAddress() || addr.isMulticastAddress()
                    || addr.isAnyLocalAddress()) {
                    throw new IllegalArgumentException(
                        "网关地址解析到受限地址：" + addr.getHostAddress());
                }
                String literal = addr.getHostAddress().toLowerCase(Locale.ROOT);
                if (literal.startsWith("169.254.")
                    || literal.equals("fd00:ec2::254")
                    || literal.equals("100.100.100.200")) {
                    throw new IllegalArgumentException(
                        "网关地址解析到受限地址：" + addr.getHostAddress());
                }
            }
        } catch (UnknownHostException ignored) {
            // DNS 解析失败不是 URL 非法：HTTP 连接阶段会给出 UNREACHABLE。
        }
    }

    private static boolean isBlockedLiteral(String host) {
        return host.equals("169.254.169.254")
            || host.equals("100.100.100.200")
            || host.equals("fd00:ec2::254")
            || host.startsWith("fe80:");
    }

    private Check checkModel(String tier, String model, String base, String key) {
        ModelsProbe models = probeModels(base, key);
        if (models.errorKind() != null && !"unsupported".equals(models.errorKind())) {
            return new Check(tier, model, false, models.httpStatus(), models.latencyMs(),
                null, models.errorKind(), models.message());
        }

        long chatStart = System.nanoTime();
        try {
            var builder = new LlmRequestBuilder(model, PROBE_MAX_TOKENS, false);
            String body = builder.buildProbe(
                List.of(Map.of("role", "user", "content", "ping")), PROBE_MAX_TOKENS);
            var req = HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                .timeout(CHAT_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + key)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            long ms = elapsedMs(chatStart);
            int code = resp.statusCode();
            if (code != 200) {
                String kind = switch (code) {
                    case 401, 403 -> "invalid_key";
                    case 402 -> "insufficient_balance";
                    case 404 -> "model_not_found";
                    case 429 -> "rate_limited";
                    default -> code >= 500 ? "unreachable" : "http_error";
                };
                return new Check(tier, model, false, code, ms, null, kind,
                    "chat 返回 HTTP " + code);
            }
            try {
                JsonObject json = JsonUtils.parseObject(resp.body());
                JsonArray choices = json == null ? null : json.getArray("choices");
                if (choices == null || choices.isEmpty()) {
                    return new Check(tier, model, false, code, ms, null, "bad_response",
                        "chat 返回 200，但没有 choices");
                }
                String finish = null;
                JsonObject choice0 = choices.getObject(0);
                if (choice0 != null) finish = choice0.getString("finish_reason");
                return new Check(tier, model, true, code, ms, finish, null,
                    "模型可用");
            } catch (RuntimeException e) {
                return new Check(tier, model, false, code, ms, null, "bad_response",
                    "chat 返回 200，但响应不是合法 JSON");
            }
        } catch (HttpTimeoutException e) {
            return new Check(tier, model, false, 0, elapsedMs(chatStart), null, "timeout",
                "chat 请求超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Check(tier, model, false, 0, elapsedMs(chatStart), null, "interrupted",
                "测试被中断");
        } catch (IOException | RuntimeException e) {
            return new Check(tier, model, false, 0, elapsedMs(chatStart), null, "unreachable",
                "chat 请求失败：" + safeMessage(e));
        }
    }

    private ModelsProbe probeModels(String base, String key) {
        long t0 = System.nanoTime();
        try {
            var req = HttpRequest.newBuilder(URI.create(base + "/models"))
                .timeout(MODELS_TIMEOUT)
                .header("Authorization", "Bearer " + key)
                .header("Accept", "application/json")
                .GET()
                .build();
            HttpResponse<Void> resp = http.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            long ms = elapsedMs(t0);
            if (code == 200) return new ModelsProbe(true, code, ms, null, "models ok");
            if (code == 401 || code == 403) {
                return new ModelsProbe(false, code, ms, "invalid_key", "认证失败");
            }
            if (code == 402) {
                return new ModelsProbe(false, code, ms, "insufficient_balance", "余额不足");
            }
            if (code == 429) {
                return new ModelsProbe(false, code, ms, "rate_limited", "请求被限流");
            }
            if (code == 404 || code == 405 || code == 501) {
                // 有些自建网关没有 /models；继续用 chat 验证。
                return new ModelsProbe(true, code, ms, "unsupported", "网关未提供 /models，继续测试 chat");
            }
            return new ModelsProbe(false, code, ms,
                code >= 500 ? "unreachable" : "http_error", "models 返回 HTTP " + code);
        } catch (HttpTimeoutException e) {
            return new ModelsProbe(false, 0, elapsedMs(t0), "timeout", "models 请求超时");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ModelsProbe(false, 0, elapsedMs(t0), "interrupted", "测试被中断");
        } catch (IOException | RuntimeException e) {
            return new ModelsProbe(false, 0, elapsedMs(t0), "unreachable",
                "连接网关失败：" + safeMessage(e));
        }
    }

    private static String requireModel(String raw, String label) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) throw new IllegalArgumentException("请填写" + label);
        if (v.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException(label + "含非法控制字符");
        }
        return v;
    }

    private static long elapsedMs(long startedNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
    }

    private static String safeMessage(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isBlank()) return e.getClass().getSimpleName();
        return m.length() > 200 ? m.substring(0, 200) : m;
    }

    private record ModelsProbe(boolean reachable, int httpStatus, long latencyMs,
                               String errorKind, String message) {}
}
