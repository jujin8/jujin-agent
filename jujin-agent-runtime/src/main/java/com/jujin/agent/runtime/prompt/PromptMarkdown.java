package com.jujin.agent.runtime.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 classpath 读取 Markdown 提示词 — 编译期打包，运行时只做一次读取。
 *
 * <p>缺失资源直接失败：提示词是产品行为，不能静默变成空串。
 */
public final class PromptMarkdown {

    private PromptMarkdown() {}

    private static final ConcurrentHashMap<String, String> CACHE = new ConcurrentHashMap<>();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^{}]+)}}");

    public static String load(Class<?> anchor, String resource) {
        return loadRaw(anchor, resource);
    }

    /** 读取并替换 {{name}} 占位符；未替换的占位符视为资源/调用错误。 */
    public static String load(Class<?> anchor, String resource, Map<String, String> vars) {
        String text = loadRaw(anchor, resource);
        if (vars != null) {
            // 先检查模板里的占位符，再替换：变量值本身可能包含 {{...}}（例如 JSON/用户材料），
            // 那不是未替换的模板占位符，不能被误判。
            Matcher m = PLACEHOLDER.matcher(text);
            while (m.find()) {
                if (!vars.containsKey(m.group(1))) {
                    throw new IllegalStateException("提示词占位符未替换: " + m.group(1)
                        + " (" + resource + ")");
                }
            }
            for (var e : vars.entrySet()) {
                text = text.replace("{{" + e.getKey() + "}}", e.getValue() == null ? "" : e.getValue());
            }
        }
        return text;
    }

    private static String loadRaw(Class<?> anchor, String resource) {
        if (anchor == null || resource == null || resource.isBlank()) {
            throw new IllegalArgumentException("prompt anchor/resource required");
        }
        String path = resource.startsWith("/") ? resource : "/" + resource;
        String key = anchor.getName() + "#" + path;
        String cached = CACHE.get(key);
        if (cached != null) return cached;
        try (InputStream in = anchor.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("提示词资源不存在: " + resource);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .strip();
            CACHE.putIfAbsent(key, text);
            return text;
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词失败: " + resource, e);
        }
    }
}
