package com.jujin.agent.analyst;

import com.jujin.agent.runtime.AgentTurn;
import com.jujin.agent.runtime.ToolCallAccumulator;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.util.List;
import java.util.Map;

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
    private final StringBuilder content = new StringBuilder();
    private boolean done;
    private String finishReason;
    private int badFrames;
    /** 流末尾可能带的 usage（`stream_options.include_usage`）；没有则 null。 */
    private com.jujin.freeway.commons.json.JsonObject usage;
    private int frames;

    /**
     * 喂一行（不含换行符）。
     *
     * @return 是否已结束（收到 {@code [DONE]} 或 {@code finish_reason} 非空）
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
            badFrames++;            // 一帧坏了不拖垮整条流
            return done;
        }
        consume(frame);
        return done;
    }

    private void consume(JsonObject frame) {
        var u = frame.getObject("usage");
        if (u != null) usage = u;
        var choices = frame.getArray("choices");
        if (choices == null || choices.size() == 0) return;
        var choice = choices.getObject(0);
        if (choice == null) return;

        String fr = choice.getString("finish_reason");
        if (fr != null && !fr.isBlank()) {
            finishReason = fr;
            done = true;
        }
        var delta = choice.getObject("delta");
        if (delta == null) return;

        String c = delta.getString("content");
        if (c != null && !c.isEmpty()) content.append(c);

        var tcs = delta.getArray("tool_calls");
        if (tcs != null) {
            for (int i = 0; i < tcs.size(); i++) {
                var tc = tcs.getObject(i);
                if (tc != null) toolCalls.accept(tc.toMap());
            }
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

    public String finishReason() {
        return finishReason;
    }

    /** 坏帧数（观测：持续升高说明上游/网关在吐非标准帧）。 */
    public int badFrames() {
        return badFrames;
    }

    public int frames() {
        return frames;
    }

    /** 收敛成与非流式一致的结果。 */
    public AgentTurn toTurn() {
        List<AgentTurn.ToolCall> calls = toolCalls.finish();
        String text = content.length() == 0 ? null : content.toString();
        return calls.isEmpty() ? AgentTurn.finalText(text == null ? "" : text)
            : new AgentTurn(calls, text);
    }

    /** 便捷：直接喂一行并忽略返回值。 */
    void feed(String line) {
        acceptLine(line);
    }

    /** 从 Map 形式（测试便利）。 */
    static String frameOf(String contentDelta) {
        return "data: {\"choices\":[{\"delta\":{\"content\":" + JsonUtils.stringify(contentDelta) + "}}]}";
    }
}
