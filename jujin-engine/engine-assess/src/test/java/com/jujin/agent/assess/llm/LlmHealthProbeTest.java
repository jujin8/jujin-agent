package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class LlmHealthProbeTest {

    @Test
    void cachesHealthForShortTtl() {
        var calls = new AtomicInteger();
        LlmClient client = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) { return JsonUtils.parseObject("{}"); }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                return JsonUtils.parseObject("{}");
            }
            @Override public LlmHealth health() {
                calls.incrementAndGet();
                return new LlmHealth(LlmHealth.Status.READY, 200, 1, "ok");
            }
        };
        var probe = new LlmHealthProbe(client);

        assertEquals(LlmHealth.Status.READY, probe.check().status());
        assertEquals(LlmHealth.Status.READY, probe.check().status());
        assertEquals(1, calls.get(), "60s 内第二次检查必须命中缓存");
    }
}
