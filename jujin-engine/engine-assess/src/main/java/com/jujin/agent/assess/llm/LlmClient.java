package com.jujin.agent.assess.llm;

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

    /**
     * 模型声明的上下文窗口（token）。0 = 未声明。
     *
     * <p>为什么要这个能力：上下文压缩的预算得从"这个模型到底能吃多少"推出来，
     * 而模型 id 是可配置的（{@code LLM_FAST_MODEL} / {@code LLM_DEEP_MODEL}）。
     * 在此之前应用只拿到输出上限（max_tokens），只能拍一个常数猜窗口。
     *
     * <p>默认 0（未声明）—— 加这个默认值是为了不惊动其它实现与测试替身。
     */
    /**
     * 这条客户端实际使用的模型标识（如 {@code deepseek-v4-pro}）。
     *
     * <p>为什么缓存键需要它：分析师缓存按"同一天同一只票"复用，但**换模型**之后
     * 旧输出不再等价 —— 2026-11-11 就出过事：用故障桩做的注入测试把当日缓存写脏，
     * 真实模型跑同一只票直接命中，把桩文本当成分析结果（全程不报错）。
     * 默认返回空串：测试替身/离线客户端不影响键（空 = "未声明模型"）。
     */
    default String modelId() {
        return "";
    }

    /**
     * 这条客户端指向的**网关**（base URL）。缓存键必须带上它 ——
     * 2026-11-11 的桩污染事故里模型名是一样的（都是默认模型），区别只在 base URL：
     * 只按模型区分，那次污染照样会命中。
     */
    default String providerId() {
        return "";
    }

    default long contextWindowTokens() {
        return 0;
    }

    /**
     * 验证当前 provider/key 是否可用；默认 unsupported，不把“未实现”伪装成 ready。
     * 实现应使用无 completion 的 /models 探测。
     */
    default LlmHealth health() {
        return LlmHealth.unknown("health check not implemented");
    }

    /** 纯文本 prompt, 返回结构化 JSON。 */
    JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException;

    /**
     * **单轮**调用：给完整 messages（含历史与 tool 结果）+ 工具声明，返回这一轮的原始响应。
     *
     * <p>客户端只回答"这一轮模型要什么"，**循环在 agent 层**（{@code AgentLoop}）——
     * 审批、停止条件、错误分类、单轮工具数上限都只在那里判一次。
     * 此前这里还有一个 {@code chatWithTools}，把"多轮循环 + 执行工具"包在 HTTP 客户端里，
     * 于是同一件事有两个答案（且那份没有审批、没有事件、没有停止语义）；2026-11-08 已删除，
     * 由 {@code scripts/check-retired.sh} 守着不让它复活。
     *
     * <p>返回原始 {@link com.jujin.freeway.commons.json.JsonObject}
     * （而非解析后的结构）是刻意的：tool_calls 的原文要原样回灌进下一轮请求，
     * 二次序列化容易丢字段。
     */
    com.jujin.freeway.commons.json.JsonObject chatTurn(
        List<java.util.Map<String, Object>> messages,
        List<Tool> tools
    ) throws IOException, InterruptedException;

    /**
     * 非流式调用，保留 message 之外的 finish_reason/usage。默认只包装
     * {@link #chatTurn}；真实客户端覆写以提供精确元数据。
     */
    default LlmTurnResult chatTurnResult(
            List<java.util.Map<String, Object>> messages,
            List<Tool> tools) throws IOException, InterruptedException {
        return LlmTurnResult.messageOnly(chatTurn(messages, tools));
    }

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
    /**
     * 单轮**结构化**调用，但把正文增量顺手交出去（PM/Plan 这类"只要 JSON"的节点用）。
     *
     * <p>默认实现退化为非流式：假 client（测试替身）不必实现流式，行为与以前完全一致。
     * 真正支持流式的实现会把增量交给 {@code onDelta}，返回值仍是解析好的 JSON。
     */
    default com.jujin.freeway.commons.json.JsonObject chatStructuredStream(
            String systemPrompt, String userMessage,
            java.util.function.Consumer<String> onDelta)
            throws java.io.IOException, InterruptedException {
        return chatStructured(systemPrompt, userMessage);
    }

    default com.jujin.agent.runtime.core.AgentReply chatTurnStream(
            List<Map<String, Object>> messages, List<Tool> tools,
            java.util.function.Consumer<String> onContentDelta) throws IOException {
        throw new UnsupportedOperationException(
            getClass().getSimpleName() + " 未实现流式（chatTurnStream）");
    }

    /** 函数/工具定义 — 用于 tool_calls 模式。 */
    record Tool(String name, String description, Map<String, Object> parameters) {}

    /** 工具调用回执 — LLM 返回的调用记录。 */
    record ToolCall(String id, String name, JsonObject args) {}

}
