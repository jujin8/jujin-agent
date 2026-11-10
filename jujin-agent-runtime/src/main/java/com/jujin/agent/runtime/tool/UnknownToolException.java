package com.jujin.agent.runtime.tool;

import java.util.Collection;

/**
 * 调用了未注册的 ability。
 *
 * <p>刻意把**可用名单**带进错误信息：这个异常最终会回到模型手里，列全名单它才能立刻
 * 改正；只说 "unknown" 会让它重试同一个错名字（本项目已踩过"统一报 Unknown tool 导致
 * 反复重试"的坑，见 ResearchManager 内的注释）。
 */
public final class UnknownToolException extends RuntimeException {

    private final String requested;
    private final Collection<String> available;

    public UnknownToolException(String requested, Collection<String> available) {
        super("Unknown ability: " + requested + " — available: " + String.join(", ", available));
        this.requested = requested;
        this.available = java.util.List.copyOf(available);
    }

    public String requested() {
        return requested;
    }

    public Collection<String> available() {
        return available;
    }
}
