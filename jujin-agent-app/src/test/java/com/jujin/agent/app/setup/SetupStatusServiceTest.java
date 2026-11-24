package com.jujin.agent.app.setup;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.agent.assess.llm.LlmEndpoint;
import com.jujin.agent.assess.llm.LlmHealth;
import com.jujin.agent.assess.llm.LlmHealthProbe;
import com.jujin.agent.assess.llm.LlmSettingsSource;
import com.jujin.agent.assess.llm.LlmTier;
import com.jujin.agent.storage.port.DataCoveragePort;
import com.jujin.agent.storage.secret.AccountSecretRepository;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SetupStatusServiceTest {

    private static final String BASE = "https://gw.example/v1";
    private static final String FAST = "fast-1";
    private static final String DEEP = "deep-1";

    private final AtomicInteger probeCalls = new AtomicInteger();
    private final AtomicInteger backfillCalls = new AtomicInteger();
    private final AtomicInteger quoteCalls = new AtomicInteger();

    private LlmHealthProbe probe(LlmHealth.Status status) {
        LlmClient client = (LlmClient) Proxy.newProxyInstance(
            LlmClient.class.getClassLoader(), new Class<?>[]{LlmClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "health" -> {
                    probeCalls.incrementAndGet();
                    yield new LlmHealth(status, status == LlmHealth.Status.READY ? 200 : 401,
                        12, "probe");
                }
                case "modelId" -> FAST;
                case "providerId" -> BASE;
                case "toString" -> "FakeLlm";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
        LlmSettingsSource settings = (account, tier) -> endpoint(tier);
        return new LlmHealthProbe(client, settings);
    }

    private static LlmEndpoint endpoint(LlmTier tier) {
        return new LlmEndpoint(BASE, null, tier == LlmTier.FAST ? FAST : DEEP);
    }

    private SetupStatusService service(String key, LlmHealth.Status healthStatus,
                                       AccountSecretRepository secrets,
                                       SetupVerificationCache verification) {
        LlmCredentialSource credentials = account -> key;
        LlmSettingsSource settings = (account, tier) -> endpoint(tier);
        BackfillStatusSource backfill = () -> {
            backfillCalls.incrementAndGet();
            return new BackfillStatusSource.Snapshot("running", true, 12,
                "2024-06-01 → 2026-06-01", "2026-11-20T00:00:00Z");
        };
        StockIndexSize stock = () -> 5323;
        DataCoveragePort coverage = dataset -> {
            quoteCalls.incrementAndGet();
            return new DataCoveragePort.Coverage(dataset, 1000, 5323, LocalDate.of(2026, 11, 19));
        };
        return new SetupStatusService(credentials, settings, probe(healthStatus), secrets,
            verification, backfill, stock, coverage);
    }

    private static AccountSecretRepository secrets(String accountKey) {
        return new AccountSecretRepository() {
            @Override public Optional<String> find(String accountId, String secretKey) {
                return accountKey == null ? Optional.empty() : Optional.of(accountKey);
            }
            @Override public Map<String, String> find(String accountId, Collection<String> keys) {
                return accountKey == null ? Map.of() : Map.of(keys.iterator().next(), accountKey);
            }
            @Override public void put(String accountId, String secretKey, String value) {}
            @Override public void clear(String accountId, String secretKey) {}
        };
    }

    @Test
    void noKeyRequiresSetupAndDoesNotProbe() {
        var verification = new SetupVerificationCache();
        var svc = service(null, LlmHealth.Status.READY, secrets(null), verification);

        var s = svc.status("local", false);

        assertFalse(s.llm().configured());
        assertTrue(s.setupRequired());
        assertEquals("CONFIGURE_LLM", s.nextStep());
        assertEquals("missing", s.llm().keySource());
        assertEquals("UNKNOWN", s.llm().health().status());
        assertEquals("unverified", s.llm().attention());
        assertEquals(0, probeCalls.get(), "默认 status 不允许触发网络探测");
    }

    @Test
    void accountKeyAndVerifiedTiersMakeSetupReady() {
        var verification = new SetupVerificationCache();
        verification.record("local", BASE, FAST, DEEP, "key-123", "fast");
        verification.record("local", BASE, FAST, DEEP, "key-123", "deep");
        var svc = service("key-123", LlmHealth.Status.READY, secrets("key-123"), verification);

        var s = svc.status("local", false);

        assertTrue(s.llm().configured());
        assertFalse(s.setupRequired());
        assertEquals("account", s.llm().keySource());
        assertTrue(s.llm().verified().get("fast"));
        assertTrue(s.llm().verified().get("deep"));
        assertEquals("READY", s.nextStep());
        assertEquals("none", s.llm().attention());
        assertEquals(0, probeCalls.get());
    }

    @Test
    void globalFallbackIsLabeledGlobalAndHealthOnlyWarns() {
        var verification = new SetupVerificationCache();
        var svc = service("global-key", LlmHealth.Status.INVALID_KEY, secrets(null), verification);

        var s = svc.status("local", true);

        assertTrue(s.llm().configured());
        assertFalse(s.setupRequired(), "key 存在时 health 失败不能把用户挡在对话外");
        assertEquals("global", s.llm().keySource());
        assertEquals("INVALID_KEY", s.llm().health().status());
        assertEquals("invalid_key", s.llm().attention());
        assertEquals("VERIFY_LLM", s.nextStep());
        assertEquals(1, probeCalls.get());
    }

    @Test
    void dataSummaryIsCachedAndMapped() {
        var svc = service("key-123", LlmHealth.Status.READY, secrets("key-123"),
            new SetupVerificationCache());

        var first = svc.status("local", false).data();
        var second = svc.status("local", false).data();

        assertEquals("running", first.backfill().status());
        assertTrue(first.backfill().running());
        assertEquals(12, first.backfill().percent());
        assertEquals("2024-06-01 → 2026-06-01", first.backfill().currentWindow());
        assertEquals(5323, first.quote().codes());
        assertEquals("2026-11-19", first.quote().latest());
        assertEquals(5323, first.stockIndexCodes());
        assertEquals(1, backfillCalls.get(), "回填摘要应短缓存");
        assertEquals(1, quoteCalls.get(), "行情覆盖应长缓存");
        assertEquals(first.backfill(), second.backfill());
    }
}
