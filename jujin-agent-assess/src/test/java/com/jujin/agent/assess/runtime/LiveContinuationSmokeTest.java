package com.jujin.agent.assess.runtime;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.llm.LlmClientDefault;
import com.jujin.agent.assess.llm.LlmTurnResult;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 provider 的 max_tokens 续写冒烟（默认不跑）：
 * {@code mvn test -Dtest=LiveContinuationSmokeTest -Dlive.continuation=true}
 *
 * <p>强制低 max_tokens + 长列表输出，验证真实网关确实返回 length，并且
 * LlmAgentModel 会发第二次请求、拼接结果。测试不打印 key/token。
 */
@EnabledIfSystemProperty(named = "live.continuation", matches = "true")
class LiveContinuationSmokeTest {

    private static final class CountClient implements LlmClient {
        final LlmClientDefault delegate;
        final List<String> contents = new ArrayList<>();
        final List<String> finishes = new ArrayList<>();

        CountClient(LlmClientDefault delegate) { this.delegate = delegate; }

        @Override public String modelId() { return delegate.modelId(); }
        @Override public String providerId() { return delegate.providerId(); }
        @Override public long contextWindowTokens() { return delegate.contextWindowTokens(); }

        @Override public JsonObject chatStructured(String s, String u) throws java.io.IOException,
                InterruptedException {
            return delegate.chatStructured(s, u);
        }

        @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t)
                throws java.io.IOException, InterruptedException {
            return delegate.chatTurn(m, t);
        }

        @Override public LlmTurnResult chatTurnResult(List<Map<String, Object>> m, List<Tool> t)
                throws java.io.IOException, InterruptedException {
            var r = delegate.chatTurnResult(m, t);
            contents.add(r.message() == null ? "" : r.message().getString("content"));
            finishes.add(r.finishReason());
            return r;
        }

        @Override public AgentReply chatTurnStream(List<Map<String, Object>> m, List<Tool> t,
                                                  java.util.function.Consumer<String> d)
                throws java.io.IOException {
            throw new UnsupportedOperationException();
        }
    }

    private static Map<String, String> config() throws Exception {
        var out = new java.util.LinkedHashMap<String, String>();
        // 可选：走生产 gateway（不读本机 provider key）
        String gatewayBase = System.getProperty("live.gateway.base", "");
        String gatewayToken = System.getProperty("live.gateway.token", "");
        if (!gatewayBase.isBlank() && !gatewayToken.isBlank()) {
            out.put("LLM_API_KEY", gatewayToken);
            out.put("LLM_BASE_URL", gatewayBase);
            out.put("LLM_FAST_MODEL", System.getProperty("live.gateway.model", "mimo-v2.6-flash"));
            return out;
        }
        Path p = Path.of(System.getProperty("user.home"), ".jujin-agent", "config.json");
        if (Files.exists(p)) {
            var o = JsonUtils.parseObject(Files.readString(p));
            if (o != null) {
                for (String k : List.of("LLM_API_KEY", "LLM_BASE_URL", "LLM_FAST_MODEL")) {
                    String v = o.getString(k);
                    if (v != null && !v.isBlank()) out.put(k, v);
                }
            }
        }
        for (String k : List.of("LLM_API_KEY", "LLM_BASE_URL", "LLM_FAST_MODEL",
                "DEEPSEEK_API_KEY")) {
            String v = System.getenv(k);
            if (v != null && !v.isBlank()) {
                out.put("DEEPSEEK_API_KEY".equals(k) ? "LLM_API_KEY" : k, v);
            }
        }
        return out;
    }

    @Test
    void realProviderLengthResponseIsContinued() throws Exception {
        var cfg = config();
        String key = cfg.getOrDefault("LLM_API_KEY", "");
        String base = cfg.getOrDefault("LLM_BASE_URL", "");
        String model = cfg.getOrDefault("LLM_FAST_MODEL", "");
        assertFalse(key.isBlank(), "未配置 LLM_API_KEY，无法做真实续写冒烟");
        assertFalse(base.isBlank());
        String mode = System.getProperty("live.gateway.base", "").isBlank() ? "direct" : "gateway";

        // 128 token 强制首轮 length（推理模型会先占 reasoning_tokens）；模型被要求输出完整长列表，不能一次写完。
        var delegate = new LlmClientDefault(key, base, model, 128);
        var client = new CountClient(delegate);
        var prompt = "请严格输出整数 1 到 300，用英文逗号分隔，全部输出；"
            + "不要省略、不要解释、不要换行。";

        var reply = new LlmAgentModel(client, "", null, true)
            .next(List.of(AgentMessage.user(prompt)), List.of());

        System.out.println("[live-continuation] mode=" + mode + " calls=" + client.contents.size()
            + " finishes=" + client.finishes
            + " firstLen=" + (client.contents.isEmpty() ? 0 : client.contents.get(0).length())
            + " finalLen=" + reply.text().length()
            + " stop=" + reply.modelStopReason());

        assertTrue(client.contents.size() >= 2,
            "真实 provider 首轮未触发续写；finishes=" + client.finishes);
        assertTrue(client.contents.get(0).length() < reply.text().length(),
            "续写后的正文应比首轮更长");
        assertTrue(reply.text().startsWith(client.contents.get(0).strip()),
            "续写不应重写/丢弃首轮正文");
        assertTrue(reply.modelStopReason() == com.jujin.agent.runtime.core.ModelStopReason.MAX_TOKENS
                || reply.modelStopReason() == com.jujin.agent.runtime.core.ModelStopReason.END_TURN);
    }
}
