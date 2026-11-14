package com.jujin.agent.runtime.event;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.jujin.agent.runtime.core.AgentCitationRegistry;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.AgentToolCall;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.ModelUsage;

/**
 * SSE 流式响应解析器 —— 把 {@code data: {...}} 行还原成"一次完整响应"。
 *
 * <p><b>它解决的问题</b>：流式下模型的一次响应被切成许多帧：正文是 {@code delta.content}
 * 的字符串增量，工具调用是 {@code delta.tool_calls} 的分片（按 {@code index} 归并，
 * 由 {@link ToolCallAccumulator} 处理）。解析器负责把**帧**拼回**语义**，
 * 并且**在首字节到达前失败才算失败** —— 一旦开始吐字，重试就会产生重复内容。
 *
 * <p>本类是**纯逻辑、无 IO**：喂行、取结果。所以流式路径的核心正确性能离线验证。
 *
 * <p><b>容错（都是实测会遇到的真形态）</b>：
 * <ul>
 *   <li>空行、{@code :} 开头的注释行（keep-alive ping）→ 忽略</li>
 *   <li>{@code data: [DONE]} → 结束</li>
 *   <li>非 {@code data:} 前缀（如 {@code event:}）→ 忽略</li>
 *   <li>单帧 JSON 坏了 → 跳过该帧（不因一帧崩掉整条流）</li>
 * </ul>
 */
public final class LlmStreamParser {

    private final ToolCallAccumulator toolCalls = new ToolCallAccumulator();
    private final AgentCitationRegistry citations = new AgentCitationRegistry();
    private final StringBuilder content = new StringBuilder();
    private final StringBuilder thinking = new StringBuilder();
    private boolean done;
    private String finishReason;
    private int badFrames;
    /** 帧能解析成 JSON，但形状不符合协议（tool_calls/delta/choices 类型错）。 */
    private boolean malformedResponse;
    /** 流末尾可能带的 usage（`stream_options.include_usage`）；没有则 null。 */
    private com.jujin.freeway.commons.json.JsonObject usage;
    private int frames;

    /**
     * 喂一行（不含换行符）。
     *
     * @return 是否已收到流终止帧（{@code [DONE]}）；{@code finish_reason} 只表示
     *         模型已给出停因，后面的 usage 帧仍必须继续读
     */
    public boolean acceptLine(String line) {
        if (line == null) return done;
        String l = line.strip();
        if (l.isEmpty() || l.startsWith(":")) return done;          // 空行 / keep-alive
        if (!l.startsWith("data:")) return done;                     // event:/id: 等忽略
        String payload = l.substring("data:".length()).strip();
        if (payload.equals("[DONE]")) {
            done = true;
            return true;
        }
        frames++;
        JsonObject frame;
        try {
            frame = JsonUtils.parseObject(payload);
        } catch (RuntimeException e) {
            badFrames++;            // 单帧 JSON 坏了仍按原有容错：跳过该帧
            return done;
        }
        try {
            consume(frame);
        } catch (RuntimeException e) {
            // 能解析成 JSON、形状却不符合协议（tool_calls 不是数组/元素不是对象等）
            // 是协议错误，不能当成网络失败去重试或回退。
            badFrames++;
            malformedResponse = true;
        }
        return done;
    }

    private void consume(JsonObject frame) {
        citations.addFrom(frame);
        var u = frame.getObject("usage");
        if (u != null) usage = u;
        var choices = frame.getArray("choices");
        if (choices == null || choices.size() == 0) return;
        var choice = choices.getObject(0);
        if (choice == null) return;

        String fr = choice.getString("finish_reason");
        if (fr != null && !fr.isBlank()) {
            finishReason = fr;
            // finish_reason 不是传输终止：stream_options.include_usage 的 usage
            // 通常还在下一帧，立即 done 会漏掉缓存/用量统计。
        }
        var delta = choice.getObject("delta");
        if (delta == null) return;
        citations.addFrom(delta);

        String c = delta.getString("content");
        if (c != null && !c.isEmpty()) content.append(c);
        // OpenAI 兼容推理模型（含 DeepSeek）把思考放在 reasoning_content；
        // 兼容部分网关使用的 reasoning 别名。
        String r = delta.getString("reasoning_content");
        if (r == null || r.isEmpty()) r = delta.getString("reasoning");
        if (r != null && !r.isEmpty()) thinking.append(r);

        Object rawToolCalls = delta.get("tool_calls");
        if (rawToolCalls == null) return;
        if (!(rawToolCalls instanceof JsonArray tcs)) {
            malformedResponse = true;
            return;
        }
        for (int i = 0; i < tcs.size(); i++) {
            Object rawCall = tcs.get(i);
            if (!(rawCall instanceof JsonObject tc)) {
                malformedResponse = true;
                continue;
            }
            toolCalls.accept(tc.toMap());
        }
    }

    /** 流里带回来的 usage（没有则 null）—— 缓存命中率就从这里取。 */
    public com.jujin.freeway.commons.json.JsonObject usage() {
        return usage;
    }

    /** 增量正文（供 UI 实时显示）。 */
    public String contentSoFar() {
        return content.toString();
    }

    /** 是否已结束。 */
    public boolean done() {
        return done;
    }

    /** 是否已经产生了任何可见/可执行内容（用于区分“没开始的网络失败”和“中途断流”）。 */
    public boolean hasPayload() {
        return content.length() > 0 || thinking.length() > 0
            || !toolCalls.isEmpty() || !citations.isEmpty();
    }

    /** 流里收到的引用来源（按 URL 去重）。 */
    public java.util.List<com.jujin.agent.runtime.core.AgentCitation> citations() {
        return citations.citations();
    }

    public String finishReason() {
        return finishReason;
    }

    /** 坏帧数（观测：持续升高说明上游/网关在吐非标准帧）。 */
    public int badFrames() {
        return badFrames;
    }

    /** 是否收到过结构上非法的帧（例如 tool_calls 不是数组/元素不是对象）。 */
    public boolean malformedResponse() {
        return malformedResponse;
    }

    public int frames() {
        return frames;
    }

    /** 收敛成与非流式一致的模型响应。 */
    public AgentReply toReply() {
        List<AgentToolCall> calls = toolCalls.finish();
        var blocks = new ArrayList<AgentContentBlock>();
        if (thinking.length() > 0 && !thinking.toString().isBlank()) {
            blocks.add(new AgentContentBlock.Thinking(thinking.toString()));
        }
        if (content.length() > 0 || !citations.isEmpty()) {
            blocks.add(new AgentContentBlock.Text(content.toString(), citations.citations()));
        }
        return new AgentReply(calls, blocks,
            ModelStopReason.from(finishReason, !calls.isEmpty()), modelUsage());
    }

    private ModelUsage modelUsage() {
        if (usage == null) return ModelUsage.empty();
        long input = longOf(usage, "input_tokens", longOf(usage, "prompt_tokens", 0));
        long output = longOf(usage, "output_tokens", longOf(usage, "completion_tokens", 0));
        long cacheCreation = longOf(usage, "cache_creation_input_tokens",
            longOf(usage, "cache_creation_tokens", 0));
        long cacheRead = longOf(usage, "cache_read_input_tokens",
            longOf(usage, "prompt_cache_hit_tokens", 0));
        return new ModelUsage(input, output, cacheCreation, cacheRead);
    }

    private static long longOf(JsonObject object, String key, long fallback) {
        try {
            Long value = object.getLong(key);
            return value == null ? fallback : value;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** 便捷：直接喂一行并忽略返回值。 */
    void feed(String line) {
        acceptLine(line);
    }

    /** 从 Map 形式（测试便利）。 */
    static String frameOf(String contentDelta) {
        return "data: {\"choices\":[{\"delta\":{\"content\":" + JsonUtils.toJson(contentDelta) + "}}]}";
    }
}
