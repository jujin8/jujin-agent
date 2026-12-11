package com.jujin.agent.http.handlers.runtime;

import com.jujin.agent.http.handlers.HttpExchangeStub;
import com.jujin.agent.http.support.ApiException;
import com.jujin.agent.llm.LlmClient;
import com.jujin.agent.llm.LlmHealth;
import com.jujin.agent.llm.LlmHealthProbe;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SystemHandlersTest {

    @Test
    void healthMapsReadyAndMissingKey() throws Exception {
        var ready = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) {
                return JsonUtils.parseObject("{}");
            }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                return JsonUtils.parseObject("{}");
            }
            @Override public LlmHealth health() {
                return new LlmHealth(LlmHealth.Status.READY, 200, 12, "ok");
            }
        };
        var ex = HttpExchangeStub.get();
        new SystemHandlers.Health(new LlmHealthProbe(ready)).handle(ex.exchange());
        assertEquals(200, ex.status());
        var body = assertInstanceOf(com.jujin.agent.http.dto.MonitorViews.AnalysisHealth.class,
            ex.json());
        assertEquals("ready", body.analysis());
        assertEquals("configured", body.llm());

        var missing = new LlmClient() {
            @Override public JsonObject chatStructured(String s, String u) {
                return JsonUtils.parseObject("{}");
            }
            @Override public JsonObject chatTurn(List<Map<String, Object>> m, List<Tool> t) {
                return JsonUtils.parseObject("{}");
            }
            @Override public LlmHealth health() {
                return new LlmHealth(LlmHealth.Status.MISSING_KEY, 0, 0, "no key");
            }
        };
        var ex2 = HttpExchangeStub.get();
        new SystemHandlers.Health(new LlmHealthProbe(missing)).handle(ex2.exchange());
        assertEquals("disabled", ((com.jujin.agent.http.dto.MonitorViews.AnalysisHealth)
            ex2.json()).analysis());
    }

    @Test
    void dataSourcesRejectsUnknownFiltersBeforeReadingFeed() {
        var topic = HttpExchangeStub.of("GET", "/api/data/sources",
            Map.of("topic", "not-a-topic"), Map.of(), null);
        var topicError = assertThrows(ApiException.class,
            () -> new SystemHandlers.DataSources(null).handle(topic.exchange()));
        assertEquals(400, topicError.status());

        var market = HttpExchangeStub.of("GET", "/api/data/sources",
            Map.of("market", "JP"), Map.of(), null);
        var marketError = assertThrows(ApiException.class,
            () -> new SystemHandlers.DataSources(null).handle(market.exchange()));
        assertEquals(400, marketError.status());
    }
}
