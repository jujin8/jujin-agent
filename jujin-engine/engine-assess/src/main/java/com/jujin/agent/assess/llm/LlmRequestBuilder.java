package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * /chat/completions 的请求体组装 —— 从 {@link LlmClientDefault} 抽出的纯构造逻辑。
 *
 * <p>为什么单独成类：请求形状（tools 还是 json_object、thinking 还是 temperature、
 * max_tokens）与"怎么发、怎么重试、怎么解析"是四件事。混在一千行里时，
 * 改一个参数要在整条调用链里找上下文；这里只依赖 model / maxTokens / thinking 三个配置。
 */
final class LlmRequestBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(LlmRequestBuilder.class);

    private final String model;
    private final int maxTokens;
    private final boolean thinking;

    LlmRequestBuilder(String model, int maxTokens, boolean thinking) {
        this.model = model;
        this.maxTokens = maxTokens;
        this.thinking = thinking;
    }

    String build(String systemPrompt, String userMessage) {
        return buildWithTools(List.of(
            Map.of("role", "system", "content", systemPrompt),
            Map.of("role", "user", "content", userMessage)), null);
    }

    /**
     * 最小连通性探针 —— **不带** tools / response_format / thinking。
     *
     * <p>setup 测试只关心网关能不能完成一次 chat；JSON mode 和工具 schema 是
     * 额外能力，不支持它们的自建网关不应被误判为不可用。
     */
    String buildProbe(List<Map<String, Object>> messages, int maxTokens) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        body.put("max_tokens", Math.max(1, maxTokens));
        try {
            return JsonUtils.toJson(body);
        } catch (RuntimeException e) {
            throw e;
        }
    }

    /** 组装 /chat/completions body — tools 为 null 时走 json_object 结构化输出。 */
    String buildWithTools(List<Map<String, Object>> messages, List<LlmClient.Tool> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            var toolDefs = new ArrayList<Map<String, Object>>();
            for (var t : tools) {
                toolDefs.add(Map.of("type", "function", "function",
                    Map.of("name", t.name(), "description", t.description(), "parameters", t.parameters())));
            }
            body.put("tools", toolDefs);
        } else {
            body.put("response_format", Map.of("type", "json_object"));
        }
        if (thinking) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", 0.3);
        }
        body.put("max_tokens", maxTokens);
        try {
            return JsonUtils.toJson(body);
        } catch (RuntimeException e) {
            LOG.warn("buildBody stringify failed model={} msgCount={} msg0Len={} error={}",
                model, messages.size(),
                !messages.isEmpty() ? String.valueOf(messages.get(0).get("content")).length() : 0,
                e.toString());
            throw e;
        }
    }

    /**
     * 在已有 body 上追加 {@code stream:true} 与 {@code include_usage}。
     *
     * <p>不重写构建逻辑（否则流式与非流式会漂移）；不加 include_usage 时，
     * 上游最后一帧不回 usage，缓存命中率就没有数据源。
     */
    static String withStreamUsage(String built) {
        return built.endsWith("}")
            ? built.substring(0, built.length() - 1)
                + ",\"stream\":true,\"stream_options\":{\"include_usage\":true}}"
            : built;
    }

    /** 按新的 max_tokens 重建请求体 — 截断重试抬升预算用，其余字段原样保留。 */
    String withMaxTokens(String body, int tokens) {
        try {
            JsonObject obj = JsonUtils.parseObject(body);
            obj.put("max_tokens", tokens);
            return JsonUtils.toJson(obj);
        } catch (RuntimeException e) {
            LOG.warn("rebuild body with max_tokens={} failed: {}", tokens, e.getMessage());
            return body;   // 重建失败 → 退回原样重放（旧行为）
        }
    }
}
