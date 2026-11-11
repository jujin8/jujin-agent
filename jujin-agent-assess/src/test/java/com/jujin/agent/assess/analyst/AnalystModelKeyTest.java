package com.jujin.agent.assess.analyst;

import com.jujin.agent.assess.core.ModelVersion;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 缓存键里的"谁产出的" = **模型 @ 网关 [#供应商指纹]**。
 *
 * <p>指纹只在供应商给的时候才进键：本机供应商（xiaomimimo）不回 system_fingerprint，
 * 加进去也没东西可加；一旦供应商给了，指纹变化就必须改变键 —— 否则"同名模型静默换实现"
 * 会继续命中旧结果。
 */
class AnalystModelKeyTest {

    private static final class Probe extends AnalystBase {
        Probe(LlmClient llm) { super(llm, null); }
        @Override public String role() { return "probe"; }
        @Override public String label() { return "探针"; }
        @Override protected String buildContext(FlowContext ctx, String code, String name, Market m) {
            return "";
        }
        @Override protected JsonObject callLlm(String context, String name, Market market) {
            return JsonUtils.parseObject("{}");
        }
        @Override protected String failMessage() { return "不可用"; }
    }

    private static LlmClient llm(String model, String provider) {
        return new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) {
                return JsonUtils.parseObject("{}");
            }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                return JsonUtils.parseObject("{}");
            }
            @Override public String modelId() { return model; }
            @Override public String providerId() { return provider; }
        };
    }

    @Test
    void keyIsModelAtProviderWithoutFingerprint() {
        ModelVersion.resetForTest();
        var key = new Probe(llm("m-key", "https://gw-key.example/v1")).modelKey();
        assertEquals("m-key@https://gw-key.example/v1", key);
    }

    @Test
    void fingerprintChangesTheKey() {
        ModelVersion.resetForTest();
        ModelVersion.observe("m-fp", "https://gw-fp.example/v1", null, "fp-A");
        var a = new Probe(llm("m-fp", "https://gw-fp.example/v1")).modelKey();
        assertTrue(a.endsWith("#fp-A"), a);

        ModelVersion.observe("m-fp", "https://gw-fp.example/v1", null, "fp-B");
        var b = new Probe(llm("m-fp", "https://gw-fp.example/v1")).modelKey();
        assertTrue(b.endsWith("#fp-B"), b);
        assertNotEquals(a, b, "指纹变了，缓存键必须跟着变");
    }
}
