package com.jujin.agent.assess.runtime;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.llm.LlmTurnResult;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentCitationRegistry;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.ModelUsage;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.event.ToolCallAccumulator;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把 {@link LlmClient} 适配成 {@link AgentModel} —— 循环在 agent 层，客户端只回答"这一轮要什么"。
 *
 * <p><b>本类只做协议翻译</b>，不做决策：
 * <ul>
 *   <li>{@link AgentMessage}（最小形态）→ OpenAI 兼容消息（system / user / assistant / tool）</li>
 *   <li>工具声明 {@link ToolSpec} → {@code tools[].function}</li>
 *   <li>原始响应 → {@link AgentReply}（文本 + 工具调用）</li>
 * </ul>
 *
 * <p><b>两处必须精确的地方</b>：
 * <ol>
 *   <li><b>assistant 消息必须带 {@code tool_calls}</b>：tool 结果没有前驱时，上游会判
 *       "tool message without preceding tool_calls"。这是循环从客户端搬到上层后最容易漏的一处。</li>
 *   <li><b>{@code tool_call_id} 必须原样带回</b>：并行多工具时它是唯一对齐凭据。</li>
 * </ol>
 *
 * <p>系统提示词在这里注入（循环不管提示词）；每次 {@link #next} 都把它放在最前，
 * 保证前缀稳定以便上游提示词缓存命中。
 */
public final class LlmAgentModel implements AgentModel {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(LlmAgentModel.class);

    /** max_tokens 续写最多追加几次（初次响应之外）。 */
    static final int MAX_CONTINUATIONS = 2;

    /**
     * 续写提示。用一条 user 消息而不是只把 assistant 放在末尾：OpenAI 兼容网关
     * 对"assistant 作最后一条"的支持不一致，带上明确的继续指令最稳。
     */
    static final String CONTINUE_PROMPT =
        "继续写完上一条回答，从停下的地方接着写；不要重复已经写过的内容，不要重新开头。";

    /** 正文增量回调（流式）；null = 走非流式。 */
    private final java.util.function.Consumer<String> onDelta;
    /** 每次最终 AgentReply 的 usage 回调（账单聚合）；null = 不上报。 */
    private final java.util.function.Consumer<ModelUsage> onUsage;

    private final LlmClient client;
    private final String systemPrompt;
    /** 是否在 max_tokens 时自动续写（chat 默认开；结构化/analyst 路径默认关）。 */
    private final boolean autoContinue;

    public LlmAgentModel(LlmClient client, String systemPrompt) {
        this(client, systemPrompt, null, false, null);
    }

    /**
     * @param onDelta 正文增量回调；传非 null 即启用流式
     */
    public LlmAgentModel(LlmClient client, String systemPrompt,
                         java.util.function.Consumer<String> onDelta) {
        this(client, systemPrompt, onDelta, false, null);
    }

    /**
     * @param autoContinue max_tokens 时是否自动再请求一次续写
     */
    public LlmAgentModel(LlmClient client, String systemPrompt,
                         java.util.function.Consumer<String> onDelta, boolean autoContinue) {
        this(client, systemPrompt, onDelta, autoContinue, null);
    }

    private LlmAgentModel(LlmClient client, String systemPrompt,
                          java.util.function.Consumer<String> onDelta,
                          boolean autoContinue,
                          java.util.function.Consumer<ModelUsage> onUsage) {
        this.client = client;
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.onDelta = onDelta;
        this.autoContinue = autoContinue;
        this.onUsage = onUsage;
    }

    /** 返回一个复用同一 client/prompt、但带增量回调的副本（流式开关）。 */
    public LlmAgentModel withDelta(java.util.function.Consumer<String> onDelta) {
        return new LlmAgentModel(client, systemPrompt, onDelta, autoContinue, onUsage);
    }

    /** 开关自动续写（chat 装配打开；PM/结构化路径保持关闭）。 */
    public LlmAgentModel withAutoContinue(boolean enabled) {
        return new LlmAgentModel(client, systemPrompt, onDelta, enabled, onUsage);
    }

    /**
     * 换本轮的 system prompt（日期 / 画像 / 记忆每轮都可能变）。
     *
     * <p>副本共享 client 与增量回调：一轮里只有提示不同，别的都不该重造。
     * 提示留在**消息列表最前面**（见 {@link #next}）—— 那是缓存命中的前提。
     */
    @Override
    public LlmAgentModel withSystemPrompt(String prompt) {
        return new LlmAgentModel(client, prompt, onDelta, autoContinue, onUsage);
    }

    @Override
    public LlmAgentModel withUsage(java.util.function.Consumer<ModelUsage> onUsage) {
        return new LlmAgentModel(client, systemPrompt, onDelta, autoContinue, onUsage);
    }

    @Override
    public long contextWindowTokens() {
        return client.contextWindowTokens();
    }

    @Override
    public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) throws Exception {
        var messages = new ArrayList<Map<String, Object>>(history.size() + 1);
        if (!systemPrompt.isBlank()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        for (var m : history) {
            messages.add(toProviderMessage(m));
        }
        var toolDefs = tools == null ? List.<LlmClient.Tool>of() : tools.stream()
            .map(s -> new LlmClient.Tool(s.name(), s.description(), s.parametersSchema()))
            .toList();

        if (onDelta != null) {
            // **流式**：正文增量即时回调（外部据此推 token 级进度），工具调用由解析器归并。
            //
            // 两条退路都只在"**还没吐过字**"时走：一旦增量已经发给用户，再用非流式重来
            // 会把同一段正文发第二遍 —— 用户看到重复内容，比慢一点更糟。
            final boolean[] emitted = {false};
            AgentReply streamed = null;
            try {
                streamed = client.chatTurnStream(messages, toolDefs, d -> {
                    emitted[0] = true;
                    onDelta.accept(d);
                });
            } catch (java.io.IOException streamFailure) {
                if (emitted[0]) throw streamFailure;
                if (!streamFallbackAllowed(streamFailure)) throw streamFailure;
                LOG.warn("流式调用失败（尚未吐字），退回非流式：{}", streamFailure.getMessage());
            }
            if (streamed != null && !streamed.hasToolCalls()
                    && (streamed.text() == null || streamed.text().isBlank()) && !emitted[0]) {
                // 网关不认 stream:true 时会回一段普通 JSON，解析器读不出正文 → 空响应。
                // 这时退回非流式重问一次，而不是把一个空答案当成模型的选择。
                LOG.warn("流式返回空正文（可能网关不支持 SSE），退回非流式重问一次");
                streamed = null;
            }
            if (streamed != null) return report(maybeContinue(streamed, messages, toolDefs));
        }

        var result = client.chatTurnResult(messages, toolDefs);
        return report(maybeContinue(toReply(result), messages, toolDefs));
    }

    private AgentReply report(AgentReply reply) {
        if (onUsage != null) onUsage.accept(reply.usage());
        return reply;
    }

    /** 把非流式 envelope 映射成 AgentReply（流式回退与续写共用）。 */
    private AgentReply toReply(LlmTurnResult result) throws java.io.IOException {
        JsonObject resp = result.message();
        if (resp == null) return AgentReply.finalText("");

        String text = resp.getString("content");
        List<AgentToolCall> calls;
        try {
            calls = extractToolCalls(resp);
        } catch (RuntimeException e) {
            // tool_calls 字段形状非法（不是数组/元素不是对象）是协议错误，
            // 不能静默当成“没有工具调用”，也不能伪装成网络故障重试。
            throw com.jujin.agent.assess.llm.LlmApiException.protocol(
                "LLM tool_calls malformed: " + e.getMessage());
        }
        var blocks = new java.util.ArrayList<AgentContentBlock>();
        List<AgentCitation> citations = AgentCitationRegistry.parse(resp);
        String reasoning = resp.getString("reasoning_content");
        if (reasoning != null && !reasoning.isBlank()) {
            blocks.add(new AgentContentBlock.Thinking(reasoning));
        }
        if ((text != null && !text.isBlank()) || !citations.isEmpty()) {
            blocks.add(new AgentContentBlock.Text(text == null ? "" : text, citations));
        }
        return new AgentReply(calls, blocks,
            modelStopReason(result.finishReason(), calls),
            modelUsage(result.usage()));
    }

    /**
     * max_tokens 自动续写。
     *
     * <p>只在"有正文、没有工具调用、停因是 MAX_TOKENS"时尝试；工具调用被截断时
     * 参数不可信，绝不能拿半截调用继续执行。续写请求带上前半段 assistant + 一条
     * 明确的继续指令，返回文本用重叠合并去重。
     */
    private AgentReply maybeContinue(AgentReply first, List<Map<String, Object>> messages,
                                     List<LlmClient.Tool> tools) throws java.io.IOException {
        if (!autoContinue) return first;
        var current = first;
        for (int attempt = 0; attempt < MAX_CONTINUATIONS; attempt++) {
            if (current.modelStopReason() != ModelStopReason.MAX_TOKENS
                    || current.hasToolCalls()
                    || current.text() == null || current.text().isBlank()) {
                return current;
            }
            // JSON 结构化输出和搜索结果/网页正文不是“自然语言最终回答”，
            // 续写会把协议/原文截断；它们应原样返回 incomplete，由调用方处理。
            if (looksLikeStructuredJson(current.text())
                    || looksLikeSearchResultText(current.text())) {
                LOG.warn("自动续写跳过：响应看起来是 JSON 或搜索结果/工具正文");
                return current;
            }
            var continuedMessages = new ArrayList<Map<String, Object>>(messages);
            continuedMessages.add(Map.of("role", "assistant", "content", current.text()));
            continuedMessages.add(Map.of("role", "user", "content", CONTINUE_PROMPT));
            LlmTurnResult result;
            AgentReply next;
            try {
                result = client.chatTurnResult(continuedMessages, tools);
                next = toReply(result);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                LOG.warn("自动续写被中断，保留已生成部分");
                return current;
            } catch (Exception e) {
                // 续写是增值路径：失败不能把已经拿到的正文也丢掉
                LOG.warn("自动续写失败（保留已生成部分）：{}", e.getMessage());
                return current;
            }
            if (next.hasToolCalls()) {
                LOG.warn("自动续写的响应要求工具调用，停止续写（不执行续写期工具）");
                return current;
            }
            String merged = appendContinuation(current.text(), next.text());
            if (merged.equals(current.text())) {
                LOG.warn("自动续写没有产生新正文，停止");
                return current;
            }
            String added = merged.substring(current.text().length());
            current = merge(current, next, merged);
            // 流式路径已经吐过前半段；续写部分也要继续推给 UI，否则界面只停在中途。
            if (onDelta != null && !added.isBlank()) {
                onDelta.accept(added);
            }
        }
        return current;
    }

    /** 合并前半段与续写：保留思考块、合并引用与 usage，停因取续写响应。 */
    private static AgentReply merge(AgentReply first, AgentReply next, String mergedText) {
        var blocks = new java.util.ArrayList<AgentContentBlock>();
        for (var block : first.blocks()) {
            if (block instanceof AgentContentBlock.Thinking) blocks.add(block);
        }
        for (var block : next.blocks()) {
            if (block instanceof AgentContentBlock.Thinking) blocks.add(block);
        }
        var citations = new AgentCitationRegistry();
        citations.addAll(first.citations());
        citations.addAll(next.citations());
        if (!mergedText.isBlank() || !citations.isEmpty()) {
            blocks.add(new AgentContentBlock.Text(mergedText, citations.citations()));
        }
        return new AgentReply(List.of(), blocks, next.modelStopReason(),
            addUsage(first.usage(), next.usage()));
    }

    private static ModelUsage addUsage(ModelUsage a, ModelUsage b) {
        return new ModelUsage(a.inputTokens() + b.inputTokens(),
            a.outputTokens() + b.outputTokens(),
            a.cacheCreationTokens() + b.cacheCreationTokens(),
            a.cacheReadTokens() + b.cacheReadTokens());
    }

    /**
     * 拼接续写正文，并去掉模型把前半段原样重复的前缀。
     *
     * <p>OpenAI 兼容网关有的把 assistant 当 prefill（只返回新增部分），有的会
     * 从开头重写；两种都要落成同一段文本。
     */
    /**
     * 最终自然语言回答是否其实是 JSON（含 ```json 代码围栏）。
     *
     * <p>只认整段 JSON，不把“正文里夹了一个对象”误判成结构化输出。
     */
    static boolean looksLikeStructuredJson(String text) {
        if (text == null) return false;
        String s = text.strip();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            int end = s.lastIndexOf("```");
            if (nl > 0 && end > nl) s = s.substring(nl + 1, end).strip();
        }
        if (!((s.startsWith("{") && s.endsWith("}"))
                || (s.startsWith("[") && s.endsWith("]")))) {
            return false;
        }
        try {
            Object parsed = JsonUtils.parse(s);
            return parsed instanceof JsonObject || parsed instanceof JsonArray;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 工具/搜索结果正文的常见开头。
     *
     * <p>只匹配开头：自然语言回答末尾附“来源：…”不应被误伤。
     */
    static boolean looksLikeSearchResultText(String text) {
        if (text == null) return false;
        String s = text.stripLeading();
        for (String prefix : new String[]{
                "来源：外部搜索", "【未配置搜索 API", "在本地语料中找到", "⚠️ 正文可疑"}) {
            if (s.startsWith(prefix)) return true;
        }
        return false;
    }

    static String appendContinuation(String first, String next) {
        String base = first == null ? "" : first;
        String tail = next == null ? "" : next;
        if (tail.isEmpty()) return base;
        if (base.isEmpty()) return tail;
        if (tail.startsWith(base)) return tail;
        int max = Math.min(base.length(), tail.length());
        for (int n = max; n > 0; n--) {
            if (base.endsWith(tail.substring(0, n))) {
                return base + tail.substring(n);
            }
        }
        return base + tail;
    }

    /** 非流式 finish_reason → 模型停因；缺省时按是否有工具调用保守推断。 */
    static ModelStopReason modelStopReason(String finishReason, List<AgentToolCall> calls) {
        return ModelStopReason.from(finishReason, calls != null && !calls.isEmpty());
    }

    /** 非流式 usage → 内部用量；缺字段按 0，不用猜测值。 */
    static ModelUsage modelUsage(JsonObject usage) {
        if (usage == null) return ModelUsage.empty();
        return new ModelUsage(
            longOf(usage, "prompt_tokens", longOf(usage, "input_tokens", 0)),
            longOf(usage, "completion_tokens", longOf(usage, "output_tokens", 0)),
            longOf(usage, "cache_creation_input_tokens", longOf(usage, "cache_creation_tokens", 0)),
            longOf(usage, "cache_read_input_tokens", longOf(usage, "prompt_cache_hit_tokens", 0)));
    }

    private static long longOf(JsonObject object, String key, long fallback) {
        try {
            Long value = object.getLong(key);
            return value == null ? fallback : value;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /**
     * 流式失败后退回非流式只适用于“网关不支持 SSE / 连接级失败”；
     * 401/402/413/协议错误/中断不应该再发一遍相同请求。
     */
    private static boolean streamFallbackAllowed(java.io.IOException failure) {
        if (!(failure instanceof com.jujin.agent.assess.llm.LlmApiException api)) return true;
        return api.kind() == com.jujin.agent.assess.llm.LlmApiException.Kind.STREAM
            || api.kind() == com.jujin.agent.assess.llm.LlmApiException.Kind.NETWORK
            || (api.kind() == com.jujin.agent.assess.llm.LlmApiException.Kind.HTTP
                && (api.retryable() || api.status() == 404
                    || api.status() == 405 || api.status() == 501));
    }

    // ── 协议翻译 ─────────────────────────────────────────────

    /** {@link AgentMessage} → OpenAI 兼容消息。包内可见，便于单测直接验形状。 */
    Map<String, Object> toProviderMessage(AgentMessage m) {
        var out = new LinkedHashMap<String, Object>();
        switch (m.role()) {
            case USER -> {
                out.put("role", "user");
                out.put("content", nullSafe(m.text()));
            }
            case ASSISTANT -> {
                out.put("role", "assistant");
                // content 为 null 时也必须出现字段：带 tool_calls 的 assistant 消息，
                // 部分上游要求 content 显式为 null 而非缺省
                out.put("content", m.text());
                if (!m.toolCalls().isEmpty()) {
                    var arr = new ArrayList<Map<String, Object>>(m.toolCalls().size());
                    for (var c : m.toolCalls()) {
                        arr.add(Map.of(
                            "id", c.id(),
                            "type", "function",
                            "function", Map.of(
                                "name", c.name(),
                                "arguments", stringifyArgs(c.args()))));
                    }
                    out.put("tool_calls", arr);
                }
            }
            case TOOL -> {
                out.put("role", "tool");
                out.put("tool_call_id", m.toolCallId());
                out.put("content", nullSafe(m.text()));
            }
        }
        return out;
    }

    /** 从原始响应里取 tool_calls（保留 id/name/args）。 */
    List<AgentToolCall> extractToolCalls(JsonObject resp) {
        JsonArray arr = resp.getArray("tool_calls");
        if (arr == null || arr.isEmpty()) return List.of();
        // 复用流式累积器：非流式完整数组只是"每个调用只有一片"的同一协议形态，
        // 这样 id/name 缺省、arguments 解析失败等边界不会两条路径各有一套答案。
        var accumulator = new ToolCallAccumulator();
        for (int i = 0; i < arr.size(); i++) {
            JsonObject tc = arr.getObject(i);
            if (tc == null) {
                throw new IllegalArgumentException("tool_calls[" + i + "] 不是对象");
            }
            // 完整数组的**数组位置**就是调用序号。部分供应商也会带 index；
            // 若直接沿用，重复/乱序的 index 会把两个完整调用归并成一个。
            var fragment = new LinkedHashMap<String, Object>(tc.toMap());
            fragment.put("index", i);
            accumulator.accept(fragment);
        }
        return accumulator.finish();
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> parseArgs(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Object parsed = com.jujin.freeway.commons.json.JsonUtils.parse(json);
            if (parsed instanceof JsonObject jo) return jo.toMap();
            if (parsed instanceof Map<?, ?> m) return (Map<String, Object>) m;
            return Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    String stringifyArgs(Map<String, Object> args) {
        if (args == null || args.isEmpty()) return "{}";
        try {
            return com.jujin.freeway.commons.json.JsonUtils.toJson(args);
        } catch (RuntimeException e) {
            return "{}";
        }
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s;
    }
}
