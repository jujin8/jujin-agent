package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.json.JsonObject;

/**
 * 一次非流式 /chat/completions 响应的最小投影：正文消息、结束原因与用量。
 *
 * <p>从 {@code LlmClientDefault.Message} 提为顶层类型：重试策略与传输层都要用它，
 * 而重试策略不该为了一个 record 反向依赖客户端。
 */
record LlmRawMessage(JsonObject raw, String finishReason, JsonObject usage) {
    String getString(String key) { return raw != null ? raw.getString(key) : null; }
}
