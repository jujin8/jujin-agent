package com.jujin.agent.abilities.support;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Tool 参数的统一解析/校验 —— 六个能力此前各写一份 normalizeCode/parseDate/intArg/schema，
 * 口径漂移时不会有编译错误，只会在某个工具里静默接受另一种输入。
 *
 * <p>这里只做**纯解析**：不读上下文、不查库、不抛 ToolResult。非法日期统一抛
 * {@link IllegalArgumentException}，由各工具翻成可读的 ToolResult。
 */
public final class ToolArgs {

    private ToolArgs() {}

    /** 6 位 A 股代码；接受 SH/SZ/BJ 前后缀。非 A 股代码返回 null。 */
    public static String normalizeCode(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip().toUpperCase(Locale.ROOT)
            .replaceAll("^(SH|SZ|BJ)", "")
            .replaceAll("\\.(SH|SZ|BJ)$", "");
        return s.matches("\\d{6}") ? s : null;
    }

    /** YYYY-MM-DD；空值返回 null，格式错抛 IllegalArgumentException。 */
    public static LocalDate parseDate(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip();
        if (s.isEmpty()) return null;
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式必须是 YYYY-MM-DD（收到 " + s + "）。");
        }
    }

    /** trim 后为空视为未传。 */
    public static String text(Object v) {
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

    /** 整数参数；缺失/非法返回 def（是否报错由调用方决定）。 */
    public static int intArg(Map<String, Object> args, String key, int def) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try {
                return Integer.parseInt(String.valueOf(v).strip());
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return def;
    }

    /** 严格整数：缺失返回 null，存在但非法也返回 null（调用方据此报错）。 */
    public static Integer intOrNull(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) return null;
        if (raw instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 布尔参数；支持 true/false、1/0、yes/no，其他返回 def。 */
    public static boolean boolArg(Map<String, Object> args, String key, boolean def) {
        Object v = args.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return switch (String.valueOf(v).strip().toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "y" -> true;
            case "false", "0", "no", "n" -> false;
            default -> def;
        };
    }

    /**
     * 逗号/空白分隔的股票代码列表：逐个归一化 A 股代码，无法识别的 token 保留原样
     * （交由工具层按市场规则校验/报错），去重保序。
     */
    public static List<String> codes(Object raw) {
        String s = text(raw);
        if (s == null) return List.of();
        var out = new java.util.LinkedHashSet<String>();
        for (String part : s.split("[,，、;；\\s]+")) {
            String token = part.strip();
            if (token.isEmpty()) continue;
            String normalized = normalizeCode(token);
            out.add(normalized != null ? normalized : token);
        }
        return List.copyOf(out);
    }

    /** 所有工具共用的 object schema 外形。 */
    public static Map<String, Object> schema(Map<String, Object> properties,
                                             List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }
}
