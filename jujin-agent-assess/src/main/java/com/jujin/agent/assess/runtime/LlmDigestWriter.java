package com.jujin.agent.assess.runtime;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.runtime.context.DigestSupport;
import com.jujin.agent.runtime.context.ContextDigest;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * 用**快档模型**生成跨轮摘要。
 *
 * <h2>为什么用快档而不是深度档</h2>
 * 摘要是"把说过的话压短"，不是推理任务；用深度模型只会更慢更贵，质量收益也看不出。
 * 真正决定质量的是 {@link ContextDigest#SYSTEM_PROMPT} 里那几条硬要求。
 *
 * <h2>失败一律返回 null</h2>
 * 上层据此**保留旧摘要**并降级为丢旧。这里绝不编一个"看起来像摘要"的东西 ——
 * 假摘要比没有摘要更糟：它会把错误事实写进后续每一轮的上下文。
 */
public final class LlmDigestWriter implements DigestSupport {

    private static final Logger LOG = LoggerFactory.getLogger(LlmDigestWriter.class);

    private final LlmClient client;

    @Inject
    public LlmDigestWriter(LlmClient client) {
        this.client = client;
    }

    @Override
    public String summarize(String previousDigest, List<String> droppedTexts) {
        if (client == null || droppedTexts == null || droppedTexts.isEmpty()) return null;
        try {
            // 用结构化调用而不是自由文本：解析失败能立刻发现，也不会把"好的，这是总结："
            // 这类开场白混进摘要（它会被当成事实带进后续每一轮）
            JsonObject resp = client.chatStructured(
                ContextDigest.SYSTEM_PROMPT + "\n只输出 JSON：{\"summary\":\"...\"}",
                ContextDigest.userPrompt(previousDigest, droppedTexts));
            if (resp == null) return null;
            String summary = resp.getString("summary");
            return ContextDigest.parse(summary);
        } catch (Exception e) {
            LOG.warn("摘要生成失败（将保留旧摘要）: {}", e.getMessage());
            return null;
        }
    }
}
