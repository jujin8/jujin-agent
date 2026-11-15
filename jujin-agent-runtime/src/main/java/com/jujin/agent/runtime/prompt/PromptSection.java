package com.jujin.agent.runtime.prompt;

/**
 * 一段有名字、有顺序的提示词片段。
 *
 * <p>名字用于比较/诊断，order 决定稳定拼接顺序；text 在装配时 trim。
 */
public record PromptSection(String name, int order, String text) {
}
