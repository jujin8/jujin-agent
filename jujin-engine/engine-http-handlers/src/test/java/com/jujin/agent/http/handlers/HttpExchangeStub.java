package com.jujin.agent.http.handlers;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.sse.SseEmitter;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 轻量 HttpExchange 测试桩：只实现 handler 实际会用到的那部分 HTTP 语义。
 *
 * <p>用动态代理避免为了几个字段实现整个 exchange；未实现的通道返回类型安全的空值，
 * 让测试专注于路由参数、状态码和 JSON 视图。
 */
public final class HttpExchangeStub {

    private final String method;
    private final String path;
    private final Map<String, String> query;
    private final Map<String, String> pathVars;
    private final Map<String, String> headers;
    private final Object body;
    private final Map<String, Object> attributes = new LinkedHashMap<>();
    private final Map<String, String> responseHeaders = new LinkedHashMap<>();

    private int status = 200;
    private Object json;
    private String text;
    private HttpExchange proxy;

    private HttpExchangeStub(String method, String path, Map<String, String> query,
                             Map<String, String> pathVars, Map<String, String> headers,
                             Object body) {
        this.method = method;
        this.path = path;
        this.query = query == null ? Map.of() : Map.copyOf(query);
        this.pathVars = pathVars == null ? Map.of() : Map.copyOf(pathVars);
        this.headers = headers == null ? Map.of() : Map.copyOf(headers);
        this.body = body;
        this.proxy = (HttpExchange) Proxy.newProxyInstance(
            HttpExchangeStub.class.getClassLoader(),
            new Class<?>[]{HttpExchange.class},
            (p, m, args) -> invoke(p, m.getName(), args));
    }

    public static HttpExchangeStub get() {
        return new HttpExchangeStub("GET", "/", Map.of(), Map.of(), Map.of(), null);
    }

    public static HttpExchangeStub of(String method, String path,
                                      Map<String, String> query,
                                      Map<String, String> pathVars,
                                      Object body) {
        return new HttpExchangeStub(method, path, query, pathVars, Map.of(), body);
    }

    public HttpExchange exchange() { return proxy; }
    public int status() { return status; }
    public Object json() { return json; }
    public String text() { return text; }
    public Map<String, String> responseHeaders() { return Map.copyOf(responseHeaders); }

    private Object invoke(Object p, String name, Object[] args) throws Exception {
        return switch (name) {
            case "method" -> method;
            case "path" -> path;
            case "queryParams" -> query.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                    e -> List.of(e.getValue())));
            case "headers" -> headers.entrySet().stream()
                .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey,
                    e -> List.of(e.getValue())));
            case "queryParam" -> args.length == 1
                ? Optional.ofNullable(query.get(String.valueOf(args[0])))
                : Optional.ofNullable(query.get(String.valueOf(args[0])))
                    .map(v -> coerce(v, (Class<?>) args[1]));
            case "pathVar" -> args.length == 1
                ? Optional.ofNullable(pathVars.get(String.valueOf(args[0])))
                : Optional.ofNullable(pathVars.get(String.valueOf(args[0])))
                    .map(v -> coerce(v, (Class<?>) args[1]));
            case "param" -> args.length == 1
                ? Optional.ofNullable(query.getOrDefault(String.valueOf(args[0]),
                    pathVars.get(String.valueOf(args[0]))))
                : Optional.ofNullable(query.getOrDefault(String.valueOf(args[0]),
                    pathVars.get(String.valueOf(args[0]))))
                    .map(v -> coerce(v, (Class<?>) args[1]));
            case "header" -> args.length == 1
                ? Optional.ofNullable(headers.get(String.valueOf(args[0]).toLowerCase(Locale.ROOT)))
                : Optional.ofNullable(headers.get(String.valueOf(args[0]).toLowerCase(Locale.ROOT)))
                    .map(v -> coerce(v, (Class<?>) args[1]));
            case "body" -> body == null ? new byte[0]
                : JsonUtils.toJson(body).getBytes(StandardCharsets.UTF_8);
            case "bodyText" -> body == null ? "" : JsonUtils.toJson(body);
            case "bodyAsJson" -> body;
            case "bodyStream" -> new java.io.ByteArrayInputStream((byte[]) invoke(p, "body", null));
            case "isSecure" -> false;
            case "sslSession" -> null;
            case "remoteAddress" -> "127.0.0.1";
            case "correlationId" -> "test-request";
            case "startTime" -> Instant.EPOCH;
            case "principal" -> null;
            case "setPrincipal" -> null;
            case "attribute" -> attributes.get(String.valueOf(args[0]));
            case "setAttribute" -> { attributes.put(String.valueOf(args[0]), args[1]); yield null; }
            case "attributes" -> Map.copyOf(attributes);
            case "routePattern" -> null;
            case "status" -> status;
            case "setStatus" -> { status = (Integer) args[0]; yield p; }
            case "setHeader", "addHeader" -> {
                responseHeaders.put(String.valueOf(args[0]), String.valueOf(args[1])); yield p;
            }
            case "addVary" -> p;
            case "json" -> { json = args[0]; yield p; }
            case "text" -> { text = String.valueOf(args[0]); yield p; }
            case "sendJson" -> { status = (Integer) args[0]; json = args[1]; yield p; }
            case "sendText" -> { status = (Integer) args[0]; text = String.valueOf(args[1]); yield p; }
            case "isCommitted" -> false;
            case "allowsBody" -> true;
            case "file" -> throw new UnsupportedOperationException("file");
            case "sse" -> throw new UnsupportedOperationException("sse");
            case "toString" -> "HttpExchangeStub(" + method + " " + path + ")";
            case "hashCode" -> System.identityHashCode(p);
            case "equals" -> p == args[0];
            default -> defaultValue(name);
        };
    }

    private static Object defaultValue(String method) {
        return switch (method) {
            case "body" -> new byte[0];
            default -> null;
        };
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object coerce(String value, Class<?> type) {
        if (type == String.class || type == Object.class) return value;
        if (type == Integer.class || type == int.class) return Integer.valueOf(value);
        if (type == Long.class || type == long.class) return Long.valueOf(value);
        if (type == Boolean.class || type == boolean.class) return Boolean.valueOf(value);
        if (type.isEnum()) return Enum.valueOf((Class<? extends Enum>) type, value);
        return value;
    }
}
