package com.jujin.agent.runtime.prompt;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 提示词片段装配 — 固定前缀 + 按 order/name 排序的片段。
 *
 * <p>与 Cindy 的 {@code assembleSystemPromptSections} 同一不变量：稳定内容在前，
 * 动态片段按显式顺序追加；空片段被过滤，片段之间用空行分隔。
 */
public final class PromptSections {

    private PromptSections() {}

    public static String assemble(String fixedPrefix, List<PromptSection> sections) {
        String prefix = fixedPrefix == null ? "" : fixedPrefix;
        String suffix = sections == null ? "" : sections.stream()
            .filter(s -> s != null && s.text() != null)
            .sorted(Comparator.comparingInt(PromptSection::order)
                .thenComparing(PromptSection::name))
            .map(PromptSection::text)
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .collect(Collectors.joining("\n\n"));
        if (suffix.isEmpty()) return prefix;
        return prefix.isEmpty() ? suffix : prefix + "\n\n" + suffix;
    }
}
