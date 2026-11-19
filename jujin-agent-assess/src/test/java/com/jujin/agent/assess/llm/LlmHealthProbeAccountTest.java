package com.jujin.agent.assess.llm;

import com.jujin.agent.runtime.identity.LlmAccountContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 健康探测必须**按账户分桶**：账户 A 的 key 失效不该让 B 也被判"未配置"，
 * 反过来也不能让一个账户的成功掩盖另一个的失败。
 */
class LlmHealthProbeAccountTest {

    private final List<String> probedAccounts = new ArrayList<>();

    private LlmClient client() {
        return (LlmClient) Proxy.newProxyInstance(
            LlmClient.class.getClassLoader(), new Class<?>[]{LlmClient.class},
            (p, m, a) -> switch (m.getName()) {
                case "health" -> {
                    probedAccounts.add(LlmAccountContext.currentOrNull());
                    yield new LlmHealth(LlmHealth.Status.READY, 200, 1, "ok");
                }
                case "modelId" -> "deepseek-chat";
                case "providerId" -> "https://api.deepseek.com";
                case "toString" -> "FakeLlm";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                default -> null;
            });
    }

    @Test
    void cachesPerAccountAndBindsTheContext() {
        var probe = new LlmHealthProbe(client());

        assertEquals(LlmHealth.Status.READY, probe.check("alpha").status());
        assertEquals(LlmHealth.Status.READY, probe.check("alpha").status());
        assertEquals(List.of("alpha"), probedAccounts, "同一账户第二次应命中缓存");

        assertEquals(LlmHealth.Status.READY, probe.check("beta").status());
        assertEquals(List.of("alpha", "beta"), probedAccounts,
            "另一个账户必须单独探测，并且探测线程上要绑定该账户");

        assertEquals(LlmHealth.Status.READY, probe.check().status());
        assertEquals(java.util.Arrays.asList("alpha", "beta", null), probedAccounts,
            "无账户 = 全局 key，缓存槽不能与账户混用");
    }

    @Test
    void endpointChangeBustsTheHealthSlot() {
        var endpoint = new java.util.concurrent.atomic.AtomicReference<>(
            new LlmEndpoint("https://gw-a.example/v1", null, "model-a"));
        LlmSettingsSource settings = (account, tier) -> "alpha".equals(account)
            ? endpoint.get() : new LlmEndpoint("https://gw.example/v1", null, "global");
        var probe = new LlmHealthProbe(client(), settings);

        probe.check("alpha");
        probe.check("alpha");
        assertEquals(List.of("alpha"), probedAccounts, "同 endpoint 应命中缓存");

        endpoint.set(new LlmEndpoint("https://gw-b.example/v1", null, "model-b"));
        probe.check("alpha");
        assertEquals(List.of("alpha", "alpha"), probedAccounts,
            "换网关/模型必须换缓存槽，不能继续显示旧探测结果");
    }
}
