package com.jujin.agent.local.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.http.handler.SetupHandlers;

import com.jujin.agent.local.http.setup.BackfillStatusSource;
import com.jujin.agent.local.http.setup.SetupStatusService;
import com.jujin.agent.local.http.setup.SetupVerificationCache;
import com.jujin.agent.local.http.setup.StockIndexSize;
import com.jujin.agent.llm.LlmCredentialSource;
import com.jujin.agent.llm.LlmEndpoint;
import com.jujin.agent.llm.LlmHealth;
import com.jujin.agent.llm.LlmHealthProbe;
import com.jujin.agent.llm.LlmSettingsSource;
import com.jujin.agent.llm.LlmTier;
import com.jujin.agent.llm.SetupLlmTester;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.agent.storage.secret.AccountSecretRepository;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class SetupHandlersTest {

    private static final class FakeCtx {
        Object body;
        String remote = "127.0.0.1";
        String queryProbe;
        int status;
        String json;
        String cacheControl;

        HttpExchange proxy() {
            return (HttpExchange) Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "bodyAsJson" -> {
                        if (body instanceof RuntimeException e) throw e;
                        yield body;
                    }
                    case "remoteAddress" -> remote;
                    case "queryParam" -> "probe".equals(a[0]) && queryProbe != null
                        ? Optional.of(queryProbe) : Optional.empty();
                    case "setHeader" -> {
                        if ("Cache-Control".equals(a[0])) cacheControl = String.valueOf(a[1]);
                        yield null;
                    }
                    case "sendJson" -> {
                        status = ((Number) a[0]).intValue();
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "pathVar" -> Optional.empty();
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }

    private static AccountSecretRepository noSecrets() {
        return new AccountSecretRepository() {
            @Override public Optional<String> find(String accountId, String secretKey) {
                return Optional.empty();
            }
            @Override public Map<String, String> find(String accountId, Collection<String> keys) {
                return Map.of();
            }
            @Override public void put(String accountId, String secretKey, String value) {}
            @Override public void clear(String accountId, String secretKey) {}
        };
    }

    private static SetupStatusService statusService() {
        LlmCredentialSource credentials = account -> null;
        LlmSettingsSource settings = (account, tier) ->
            new LlmEndpoint("https://api.deepseek.com/v1", null,
                tier == LlmTier.FAST ? "deepseek-v4-flash" : "deepseek-v4-pro");
        LlmHealthProbe probe = new LlmHealthProbe((com.jujin.agent.llm.LlmClient)
            Proxy.newProxyInstance(
                com.jujin.agent.llm.LlmClient.class.getClassLoader(),
                new Class<?>[]{com.jujin.agent.llm.LlmClient.class},
                (p, m, a) -> switch (m.getName()) {
                    case "health" -> new LlmHealth(LlmHealth.Status.READY, 200, 1, "ok");
                    case "modelId" -> "m";
                    case "providerId" -> "https://api.deepseek.com/v1";
                    case "toString" -> "FakeLlm";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                }), settings);
        BackfillStatusSource backfill = BackfillStatusSource.Snapshot::idle;
        StockIndexSize stock = () -> 0;
        DataCoveragePort coverage = dataset ->
            new DataCoveragePort.Coverage(dataset, 0, 0, (LocalDate) null);
        return new SetupStatusService(credentials, settings, probe, noSecrets(),
            new SetupVerificationCache(), backfill, stock, coverage);
    }

    @Test
    void localLoopbackGetsStatusAndNoStore() throws Exception {
        var ctx = new FakeCtx();
        new SetupHandlers.Status(statusService()).handle(ctx.proxy());

        assertEquals(200, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("\"setupRequired\":true"), ctx.json);
        assertTrue(ctx.json.contains("\"nextStep\":\"CONFIGURE_LLM\""), ctx.json);
        assertEquals("no-store", ctx.cacheControl);
    }

    @Test
    void cloudAndNonLoopbackAreHiddenBehind404() throws Exception {
        String old = System.getProperty("agent.profile");
        try {
            System.setProperty("agent.profile", "cloud");
            var cloud = new FakeCtx();
            new SetupHandlers.Status(null).handle(cloud.proxy());
            assertEquals(404, cloud.status);
            assertEquals("no-store", cloud.cacheControl);
        } finally {
            if (old == null) System.clearProperty("agent.profile");
            else System.setProperty("agent.profile", old);
        }

        var remote = new FakeCtx();
        remote.remote = "10.1.2.3";
        new SetupHandlers.Status(null).handle(remote.proxy());
        assertEquals(404, remote.status);
        assertTrue(remote.json.contains("not found"), remote.json);
    }

    @Test
    void testingAnotherGatewayWithoutKeyNeverReusesStoredKey() throws Exception {
        LlmSettingsSource settings = (account, tier) ->
            new LlmEndpoint("http://127.0.0.1:9/v1", null, "m");
        LlmCredentialSource credentials = account -> "stored-key-123456";
        var handler = new SetupHandlers.LlmTest(settings, credentials,
            new SetupLlmTester(), new SetupVerificationCache());

        var ctx = new FakeCtx();
        ctx.body = Map.of("baseUrl", "http://127.0.0.1:8/v1",
            "fastModel", "m", "deepModel", "m");

        handler.handle(ctx.proxy());

        assertEquals(400, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("不会把已保存的 key 发到新地址"), ctx.json);
        assertEquals("no-store", ctx.cacheControl);
    }

    @Test
    void malformedJsonReturns400() throws Exception {
        LlmSettingsSource settings = (account, tier) ->
            new LlmEndpoint("https://api.deepseek.com/v1", null, "m");
        var handler = new SetupHandlers.LlmTest(settings, account -> null,
            new SetupLlmTester(), new SetupVerificationCache());

        var ctx = new FakeCtx();
        ctx.body = new IllegalArgumentException("not json");
        handler.handle(ctx.proxy());

        assertEquals(400, ctx.status, ctx.json);
        assertEquals("no-store", ctx.cacheControl);
    }

    @Test
    void metadataAddressIsRejectedEvenWithKey() throws Exception {
        LlmSettingsSource settings = (account, tier) ->
            new LlmEndpoint("https://api.deepseek.com/v1", null, "m");
        LlmCredentialSource credentials = account -> null;
        var handler = new SetupHandlers.LlmTest(settings, credentials,
            new SetupLlmTester(), new SetupVerificationCache());

        var ctx = new FakeCtx();
        ctx.body = Map.of("baseUrl", "http://169.254.169.254/latest",
            "fastModel", "m", "deepModel", "m", "apiKey", "key-123");

        handler.handle(ctx.proxy());

        assertEquals(400, ctx.status, ctx.json);
        assertEquals("no-store", ctx.cacheControl);
    }

    @Test
    void loopbackParsingFailsClosed() {
        assertTrue(SetupHandlers.isLoopback("127.0.0.1"));
        assertTrue(SetupHandlers.isLoopback("::1"));
        assertTrue(SetupHandlers.isLoopback("0:0:0:0:0:0:0:1"));
        assertFalse(SetupHandlers.isLoopback(""));
        assertFalse(SetupHandlers.isLoopback(null));
        assertFalse(SetupHandlers.isLoopback("10.0.0.1"));
    }
}
