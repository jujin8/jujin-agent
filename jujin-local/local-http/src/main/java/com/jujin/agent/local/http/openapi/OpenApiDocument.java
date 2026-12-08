package com.jujin.agent.local.http.openapi;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.route.PendingHandler;
import com.jujin.freeway.http.route.Route;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从**真实路由表** + {@link ApiContracts} 生成 OpenAPI 3.1 文档。
 *
 * <p>单一来源：路由决定 path/method/operationId，契约决定 schema；不再手写第二份
 * 路径清单。未建模的路由仍然出现在文档里，但响应是通用 JSON 对象并带
 * {@code x-unmodeled} 原因 —— 不假装已经定义好。
 */
public final class OpenApiDocument {

    private static final Pattern PATH_VAR = Pattern.compile("\\{([^}/]+)}");

    private OpenApiDocument() {}

    public static String render(List<Route> routes) {
        var paths = new TreeMap<String, TreeMap<String, Map<String, Object>>>();
        int modeled = 0;
        int unmodeled = 0;

        for (Route route : routes) {
            String method = route.method().toLowerCase(Locale.ROOT);
            var declared = ApiContracts.find(route.method(), route.path());
            ApiOperation contract = declared.orElseGet(() -> fallback(route));
            if (declared.isPresent()) modeled++; else unmodeled++;

            var operation = operationJson(route, contract);
            paths.computeIfAbsent(route.path(), k -> new TreeMap<>()).put(method, operation);
        }

        var root = new LinkedHashMap<String, Object>();
        root.put("openapi", "3.1.0");
        root.put("info", ordered(
            "title", "jujin-agent HTTP API",
            "version", "0.1.12",
            "description", "由 jujin-local-http 的路由表 + ApiContracts 自动生成"
                + "（OpenApiSnapshotTest）。不要手改：改路由/schema 后按测试类注释重新生成，"
                + "并 review diff。"));
        root.put("paths", paths);
        root.put("components", ordered("schemas", componentJson(usedRefs(paths))));
        root.put("x-contract-coverage", ordered(
            "total", routes.size(), "modeled", modeled, "unmodeled", unmodeled));
        return JsonUtils.toPrettyJson(root) + "\n";
    }

    /** 未建模：仍给通用对象 + 明确标记，覆盖率棘轮据此统计。 */
    private static ApiOperation fallback(Route route) {
        String media = mediaType(route.path());
        Schema ok = "application/json".equals(media)
            ? Schemas.freeform("尚未建模的 JSON 响应")
            : Schemas.str();
        return new ApiOperation(route.method(), route.path(), "未建模的路由",
            List.of(), null, Map.of("200", ok),
            "未建模：" + ("application/json".equals(media)
                ? "响应仍是 Map 拼接，等待按域补 DTO/schema"
                : "非 JSON 响应（SSE/HTML/导出），不套 JSON schema"));
    }

    private static Map<String, Object> operationJson(Route route, ApiOperation contract) {
        String media = mediaType(route.path());
        var op = new LinkedHashMap<String, Object>();
        op.put("operationId", handlerName(route));
        op.put("summary", contract.summary());

        var params = parametersJson(contract, route.path());
        if (!params.isEmpty()) op.put("parameters", params);
        if (contract.requestBody() != null) {
            op.put("requestBody", ordered(
                "required", true,
                "content", ordered("application/json",
                    ordered("schema", Schemas.toJson(contract.requestBody())))));
        }

        var responses = new TreeMap<String, Object>();
        for (var e : contract.responses().entrySet()) {
            // 2xx 用路由本身的媒体类型；4xx/5xx 仍由 ErrorMapper 输出 JSON。
            String type = e.getKey().startsWith("2") ? media : "application/json";
            Schema schema = "application/json".equals(type) ? e.getValue() : Schemas.str();
            responses.put(e.getKey(), responseJson(e.getKey(), schema, type));
        }
        responses.put("default", responseJson("default", Schemas.ref("ErrorBody"), "application/json"));
        op.put("responses", responses);
        if (contract.unmodeledReason() != null) op.put("x-unmodeled", contract.unmodeledReason());
        return op;
    }

    private static List<Map<String, Object>> parametersJson(ApiOperation contract, String path) {
        var out = new ArrayList<Map<String, Object>>();
        var declaredPath = new HashSet<String>();
        for (var p : contract.parameters()) {
            out.add(parameterJson(p));
            if ("path".equals(p.in())) declaredPath.add(p.name());
        }
        // 路由模板里的每个 {var} 都必须在 parameters 里出现；契约漏写时补 string path 参数，
        // 而不是生成一份不合法的 OpenAPI。
        Matcher m = PATH_VAR.matcher(path);
        while (m.find()) {
            String name = m.group(1);
            if (!declaredPath.contains(name)) {
                out.add(parameterJson(ApiParameter.path(name, "路径参数")));
            }
        }
        return out;
    }

    private static Map<String, Object> parameterJson(ApiParameter p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("name", p.name());
        m.put("in", p.in());
        m.put("required", p.required());
        if (p.description() != null && !p.description().isBlank()) {
            m.put("description", p.description());
        }
        m.put("schema", Schemas.toJson(p.schema()));
        return m;
    }

    private static Map<String, Object> responseJson(String status, Schema schema, String media) {
        return ordered(
            "description", description(status),
            "content", ordered(media, ordered("schema", Schemas.toJson(schema))));
    }

    /**
     * 路由的 2xx 媒体类型。SSE/HTML/导出不是 JSON，不能套 JSON schema ——
     * 假装成 application/json 比标成 unmodeled 更误导。
     */
    private static String mediaType(String path) {
        if (path.endsWith("/stream") || path.endsWith("/events")) return "text/event-stream";
        if (path.endsWith("/report")) return "text/html";
        if (path.endsWith("/export")) return "text/csv";
        return "application/json";
    }

    private static String description(String status) {
        return switch (status) {
            case "200" -> "OK";
            case "202" -> "Accepted（异步任务已提交）";
            case "400" -> "请求参数错误";
            case "404" -> "资源不存在";
            case "409" -> "状态冲突";
            case "429" -> "限流/并发已满";
            case "502" -> "上游失败";
            case "503" -> "未就绪（模型未配置等）";
            default -> "错误";
        };
    }

    /** 收集所有 $ref（含组件内部的传递引用），并渲染 components.schemas。 */
    private static Map<String, Object> componentJson(Set<String> refs) {
        var schemas = new TreeMap<String, Object>();
        var queue = new ArrayDeque<>(refs);
        var seen = new HashSet<String>();
        while (!queue.isEmpty()) {
            String name = queue.poll();
            if (!seen.add(name)) continue;
            Schema schema = ApiContracts.components().get(name);
            if (schema == null) {
                throw new IllegalStateException("OpenAPI 悬空引用: #/components/schemas/" + name);
            }
            schemas.put(name, Schemas.toJson(schema));
            var inner = new LinkedHashSet<String>();
            Schemas.collectRefs(schema, inner);
            queue.addAll(inner);
        }
        return schemas;
    }

    /** 从渲染后的 paths 里挖出所有 $ref 名字（避免再遍历一遍契约对象）。 */
    @SuppressWarnings("unchecked")
    private static Set<String> usedRefs(Map<String, TreeMap<String, Map<String, Object>>> paths) {
        var refs = new LinkedHashSet<String>();
        refs.add("ErrorBody");
        for (var byMethod : paths.values()) {
            for (var op : byMethod.values()) {
                var params = (List<Map<String, Object>>) op.get("parameters");
                if (params != null) {
                    for (var p : params) collectFromJson((Map<String, Object>) p.get("schema"), refs);
                }
                var body = (Map<String, Object>) op.get("requestBody");
                if (body != null) collectFromContent(body, refs);
                var responses = (Map<String, Object>) op.get("responses");
                if (responses != null) {
                    for (var resp : responses.values()) collectFromContent((Map<String, Object>) resp, refs);
                }
            }
        }
        return refs;
    }

    @SuppressWarnings("unchecked")
    private static void collectFromContent(Map<String, Object> response, Set<String> refs) {
        var content = (Map<String, Object>) response.get("content");
        if (content == null) return;
        for (var entry : content.values()) {
            var media = (Map<String, Object>) entry;
            collectFromJson((Map<String, Object>) media.get("schema"), refs);
        }
    }

    @SuppressWarnings("unchecked")
    private static void collectFromJson(Map<String, Object> node, Set<String> refs) {
        if (node == null) return;
        Object ref = node.get("$ref");
        if (ref instanceof String s && s.startsWith("#/components/schemas/")) {
            refs.add(s.substring("#/components/schemas/".length()));
            return;
        }
        var props = (Map<String, Object>) node.get("properties");
        if (props != null) {
            for (var v : props.values()) collectFromJson((Map<String, Object>) v, refs);
        }
        var items = (Map<String, Object>) node.get("items");
        if (items != null) collectFromJson(items, refs);
        var anyOf = (List<Map<String, Object>>) node.get("anyOf");
        if (anyOf != null) {
            for (var v : anyOf) collectFromJson(v, refs);
        }
    }

    private static String handlerName(Route route) {
        return route.handler() instanceof PendingHandler ph
            ? ph.handlerType().getSimpleName()
            : route.handler().getClass().getSimpleName();
    }

    /** 有序 Map —— JsonWriter 按 Map 迭代顺序输出，Map.of 的顺序在不同 JVM 间不稳定。 */
    private static Map<String, Object> ordered(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }
}
