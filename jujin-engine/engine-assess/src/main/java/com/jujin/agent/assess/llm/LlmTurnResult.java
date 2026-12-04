package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

/**
 * 非流式模型响应的原始 envelope：message + finish_reason + usage。
 *
 * <p>旧 {@code chatTurn} 只回 message，导致适配层拿不到停因和用量；本类型只给
 * {@link LlmClientDefault} 与 {@link com.jujin.agent.assess.runtime.LlmAgentModel}
 * 传递这三块，不改变既有的 raw-message 契约。
 */
public record LlmTurnResult(JsonObject message, String finishReason, JsonObject usage) {
    public LlmTurnResult {
        if (message == null) message = JsonUtils.parseObject("{}");
    }

    public static LlmTurnResult messageOnly(JsonObject message) {
        return new LlmTurnResult(message, null, null);
    }
}
