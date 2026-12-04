package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * LLM 响应的内容层解析：模型正文 → JSON、拒答识别、拒答摘录。
 *
 * <p>从 {@link LlmClientDefault} 抽出。这里不碰 HTTP、不碰重试，输入输出都是字符串，
 * 所以可以离线测；协议外壳（choices/message/usage）的解析在传输层。
 */
final class LlmResponseParser {

    private static final Logger LOG = LoggerFactory.getLogger(LlmResponseParser.class);

    private LlmResponseParser() {}

    static JsonObject parseJsonSafely(String content) {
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

    /** 拒答正文的短摘录（日志/异常消息用，不把整段原文塞进异常）。 */
    static String refusalExcerpt(String content) {
        String s = content.strip();
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }
}
