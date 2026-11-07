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

    /**
     * **单轮**调用：给完整 messages（含历史与 tool 结果）+ 工具声明，返回这一轮的原始响应。
     *
     * <p>为什么不复用 {@link #chatWithTools}：那个方法把"多轮循环 + 执行工具"都包在客户端里，
     * 而新的 {@code AgentLoop} 要求控制流在模型侧、循环在 agent 层 —— 客户端只该回答
     * "这一轮模型要什么"。返回原始 {@link com.jujin.freeway.commons.json.JsonObject}
     * （而非解析后的结构）是刻意的：tool_calls 的原文要原样回灌进下一轮请求，
     * 二次序列化容易丢字段。
     */
    com.jujin.freeway.commons.json.JsonObject chatTurn(
        List<java.util.Map<String, Object>> messages,
        List<Tool> tools
    ) throws IOException, InterruptedException;

    /**
     * **流式**单轮：边收边把正文增量交给 {@code onContentDelta}，返回收敛后的完整一轮。
     *
     * <p><b>为什么要它</b>：非流式下，"agent 在想什么"只能到**工具粒度**可见
     * （`tool_started` / `tool_finished`）。模型思考的那十几秒、几十秒里，
     * 用户看到的是空白 —— 而这正是最需要反馈的时候。token 粒度只能靠流式拿到。
     *
     * <p>默认实现抛 {@link UnsupportedOperationException}：**不静默降级成非流式**
     * —— 静默降级的现象是"流式开关打开了但没效果"，排查会从网络一路查到 UI。
     */
    default com.jujin.agent.runtime.AgentTurn chatTurnStream(
            List<Map<String, Object>> messages, List<Tool> tools,
            java.util.function.Consumer<String> onContentDelta) throws IOException {
        throw new UnsupportedOperationException(
            getClass().getSimpleName() + " 未实现流式（chatTurnStream）");
    }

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
