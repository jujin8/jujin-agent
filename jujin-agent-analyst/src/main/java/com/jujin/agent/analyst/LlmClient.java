package com.jujin.agent.analyst;

import com.jujin.freeway.commons.json.JsonObject;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * LLM 客户端接口 — 分析引擎与 LLM API 之间的唯一契约。
 *
 * <p>两个核心方法覆盖了全部诊断场景：
 * <ul>
 *   <li>{@link #chatStructured} — 纯文本 prompt 返回结构化 JSON
 *   <li>{@link #chatWithTools} — 多轮工具调用 (tool_calls)
 * </ul>
 *
 * <p>IoC 绑定三种注入标识:
 * <ul>
 *   <li>{@code "fast"} — FastLlmClient（分析师层；预算数值以 LlmClientDefault 常量为准）
 *   <li>{@code "deep"} — DeepLlmClient (manager/plan, 8192 tokens)
 *   <li>{@code "thinking"} — ThinkingLlmClient (PM, 16384、启用 thinking/reasoning；
 *       空正文伴随 finish=length 时由客户端翻倍预算重发，见 {@code callForContent})
 * </ul>
 *
 * @see LlmClientDefault
 */
public interface LlmClient {

    /** 纯文本 prompt, 返回结构化 JSON。 */
    JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException;

    /** 多轮工具调用 (tool_calls), 绑 executor 处理工具函数。 */
    JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<Tool> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException;

    /** 函数/工具定义 — 用于 tool_calls 模式。 */
    record Tool(String name, String description, Map<String, Object> parameters) {}

    /** 工具调用回执 — LLM 返回的调用记录。 */
    record ToolCall(String id, String name, JsonObject args) {}

    /** 工具函数执行器 — 每个被调用的工具函数由外部实现。 */
    @FunctionalInterface
    interface ToolExecutor {
        String execute(String toolName, JsonObject args);
    }

}
