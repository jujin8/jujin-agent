package com.jujin.agent.abilities.system;

import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.agent.assess.llm.LlmEndpoint;
import com.jujin.agent.assess.llm.LlmHealth;
import com.jujin.agent.assess.llm.LlmHealthProbe;
import com.jujin.agent.assess.llm.LlmSettingsSource;
import com.jujin.agent.assess.llm.LlmTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 模型健康工具：**只读缓存、不主动联网、不输出密钥**。
 *
 * <p>{@code peek} 没有缓存时必须显示 UNKNOWN（未探测），而不是顺手打一次上游；
 * 这不是性能问题 —— 查健康本身不能产生额度消耗或隐式副作用。
 */
class SystemAbilityTest {

    static final class FakeClient implements LlmClient {
        int calls;
        LlmHealth result = new LlmHealth(LlmHealth.Status.READY, 200, 12, "ok");

        @Override public LlmHealth health() {
            calls++;
            return result;
        }

        @Override public com.jujin.freeway.commons.json.JsonObject chatTurn(
                java.util.List<java.util.Map<String, Object>> messages,
                java.util.List<LlmClient.Tool> tools) {
            throw new UnsupportedOperationException("本测试只关心 health()");
        }

        @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(
                String systemPrompt, String userMessage) {
            throw new UnsupportedOperationException("本测试只关心 health()");
        }
    }

    private static final LlmSettingsSource SETTINGS = (account, tier) ->
        new LlmEndpoint("https://api.example.test/v1", null,
            tier == LlmTier.FAST ? "fast-model" : "deep-model");

    private static final LlmCredentialSource CONFIGURED =
        account -> "local".equals(account) ? "sk-secret-value" : null;

    private static Tool tool(SystemAbility ability) {
        return ability.toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_model_health"))
            .findFirst().orElseThrow();
    }

    @Test
    void readyFromCacheWithoutExtraNetwork() throws Exception {
        var client = new FakeClient();
        var probe = new LlmHealthProbe(client);
        assertEquals(LlmHealth.Status.READY, probe.check("local").status());
        assertEquals(1, client.calls, "前提：检查时探测一次");

        var t = tool(new SystemAbility(probe, SETTINGS, CONFIGURED));
        var r = t.invoke(Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("configured：是"), r.text());
        assertTrue(r.text().contains("READY"), r.text());
        assertTrue(r.text().contains("延迟 12 ms"), r.text());
        assertTrue(r.text().contains("fast-model"), r.text());
        assertTrue(r.text().contains("deep-model"), r.text());
        assertTrue(r.text().contains("https://api.example.test/v1"), r.text());
        assertTrue(r.text().contains("不主动联网"), r.text());

        assertEquals(1, client.calls, "工具只能读缓存，不得再次探测");
        t.invoke(Map.of());
        assertEquals(1, client.calls, "重复调用也不得联网");

        assertFalse(r.text().contains("sk-secret-value"), "绝不能输出密钥: " + r.text());
        assertEquals(Sensitivity.READ, t.spec().sensitivity());
    }

    @Test
    void unconfiguredWithNoCacheIsUnknown() throws Exception {
        var client = new FakeClient();
        var probe = new LlmHealthProbe(client);

        var r = tool(new SystemAbility(probe, SETTINGS, account -> null)).invoke(Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("configured：否"), r.text());
        assertTrue(r.text().contains("UNKNOWN"), r.text());
        assertTrue(r.text().contains("未探测"), r.text());
        assertEquals(0, client.calls, "无缓存时 peek 不得联网");
    }

    @Test
    void configuredButNotProbedIsExplicitlyUnknown() throws Exception {
        var client = new FakeClient();
        var probe = new LlmHealthProbe(client);

        var r = tool(new SystemAbility(probe, SETTINGS, CONFIGURED)).invoke(Map.of());

        assertTrue(r.text().contains("configured：是"), r.text());
        assertTrue(r.text().contains("UNKNOWN（未探测或缓存已过期）"), r.text());
        assertEquals(0, client.calls, "不要为了显示状态而主动探测");
    }

    @Test
    void missingDependenciesAreExplicit() throws Exception {
        var r = tool(new SystemAbility()).invoke(Map.of());

        assertEquals(ToolStatus.OK, r.status(), r.text());
        assertTrue(r.text().contains("未知（凭证源未注入）"), r.text());
        assertTrue(r.text().contains("UNKNOWN"), r.text());
        assertTrue(r.text().contains("未注入"), r.text());
    }

    /** 只读工具不能进审批清单（P2 三工具均 READ）。 */
    @Test
    void isReadOnlyAndRegistered() {
        var reg = new ToolRegistry().registerAll(new SystemAbility()
            .toolsFor(AbilityContext.local("CN")));
        assertTrue(reg.has("get_model_health"));
        assertFalse(reg.sideEffectingNames().contains("get_model_health"));
        assertEquals(Sensitivity.READ, reg.specs().get(0).sensitivity());
    }
}
