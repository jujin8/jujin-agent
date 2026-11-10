package com.jujin.agent.analyst;

import com.jujin.agent.analyst.llm.LlmClient;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.util.List;

/**
 * {@link LlmClient} 的测试桩 — 返回录制的固定 JSON。
 *
 * <p>用法:
 * <pre>{@code
 * var fake = LlmClientFake.of("{\"decision\":\"BUY\",\"position\":80,\"confidence\":75}");
 * var result = fake.chatStructured("prompt", "msg");
 * assertEquals("BUY", result.getString("decision"));
 * }</pre>
 *
 * <p>此前这里还有一套"chatStructured 与 chatWithTools 各设一个响应"的双响应构造 ——
 * {@code chatWithTools} 2026-11-08 删除后，那套 API 没有使用者了，一并移除。
 * 工具循环现在走 {@code AgentLoop}，要驱动它的测试请实现 {@code AgentModel}。
 */
public class LlmClientFake implements LlmClient {

    private final JsonObject structuredResponse;

    /** 返回同一固定 JSON。 */
    public LlmClientFake(JsonObject fixedResponse) {
        this.structuredResponse = fixedResponse;
    }

    /** 从 JSON 字符串创建。 */
    public static LlmClientFake of(String json) {
        return new LlmClientFake(JsonUtils.parseObject(json));
    }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        return structuredResponse;
    }

    @Override
    public JsonObject chatTurn(java.util.List<java.util.Map<String, Object>> messages,
                              java.util.List<Tool> tools) {
        return com.jujin.freeway.commons.json.JsonUtils.parseObject("{}");
    }
}
