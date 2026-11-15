package com.jujin.agent.runtime.prompt;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * 从 classpath 读取 Markdown 提示词 — 编译期打包，运行时只做一次读取。
 *
 * <p>缺失资源直接失败：提示词是产品行为，不能静默变成空串。
 */
public final class PromptMarkdown {

    private PromptMarkdown() {}

    public static String load(Class<?> anchor, String resource) {
        if (anchor == null || resource == null || resource.isBlank()) {
            throw new IllegalArgumentException("prompt anchor/resource required");
        }
        String path = resource.startsWith("/") ? resource : "/" + resource;
        try (InputStream in = anchor.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("提示词资源不存在: " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8)
                .replace("\r\n", "\n")
                .strip();
        } catch (IOException e) {
            throw new UncheckedIOException("读取提示词失败: " + resource, e);
        }
    }
}
