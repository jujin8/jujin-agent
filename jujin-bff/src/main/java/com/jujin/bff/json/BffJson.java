package com.jujin.bff.json;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** BFF 的最小平面 JSON 读写；登录/刷新请求只有一层字符串字段，不引入 JSON 依赖。 */
public final class BffJson {

    private static final Pattern STRING = Pattern.compile(
        "\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");

    private BffJson() {}

    private static final Pattern SCALAR = Pattern.compile(
        "\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*(?:\"((?:\\\\.|[^\"\\\\])*)\"|(-?\\d+(?:\\.\\d+)?)|(true|false))");

    public static Map<String, String> scalarFields(String json) {
        var out = new LinkedHashMap<String, String>();
        if (json == null || json.isBlank()) return out;
        Matcher m = SCALAR.matcher(json);
        while (m.find()) {
            String value = m.group(2) != null ? unescape(m.group(2))
                : m.group(3) != null ? m.group(3) : m.group(4);
            out.put(unescape(m.group(1)), value);
        }
        return out;
    }

    public static Map<String, String> stringFields(String json) {
        var out = new LinkedHashMap<String, String>();
        if (json == null || json.isBlank()) return out;
        Matcher m = STRING.matcher(json);
        while (m.find()) out.put(unescape(m.group(1)), unescape(m.group(2)));
        return out;
    }

    public static String object(Map<String, ?> values) {
        var sb = new StringBuilder("{");
        boolean first = true;
        for (var e : values.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(escape(e.getKey())).append("\":");
            value(sb, e.getValue());
        }
        return sb.append('}').toString();
    }

    private static void value(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Number || v instanceof Boolean) {
            sb.append(v);
        } else if (v instanceof Map<?, ?> map) {
            var m = new java.util.LinkedHashMap<String, Object>();
            map.forEach((k, val) -> m.put(String.valueOf(k), val));
            sb.append(object(m));
        } else if (v instanceof Iterable<?> list) {
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(',');
                first = false;
                value(sb, item);
            }
            sb.append(']');
        } else {
            sb.append('"').append(escape(String.valueOf(v))).append('"');
        }
    }

    public static final class MissingField extends Exception {
        public MissingField(String message) { super(message); }
    }

    public static String error(String code, String message) {
        return object(Map.of("error", message, "code", code));
    }

    public static String error(String code, String message, Object details) {
        if (details == null) return error(code, message);
        var m = new LinkedHashMap<String, Object>();
        m.put("error", message);
        m.put("code", code);
        m.put("details", details);
        return object(m);
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    private static String unescape(String s) {
        return s.replace("\\\"", "\"").replace("\\\\", "\\")
            .replace("\\n", "\n").replace("\\r", "\r").replace("\\t", "\t");
    }
}
