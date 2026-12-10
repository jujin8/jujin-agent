package com.jujin.agent.abilities.profile;

import com.jujin.agent.account.profile.InvestorProfile;
import com.jujin.agent.account.profile.ProfileFacts;
import com.jujin.agent.account.profile.UserProfilePort;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 画像工具 —— **一次写字段**（多轮状态机已于 2026-11-05 退场）。
 *
 * <p>三条纪律：
 * <ol>
 *   <li>**部分更新**：没给的字段不动（用户常常只想改一项）</li>
 *   <li>**解析不出来就报错**：不静默回落到默认值 —— "我说进取型却被存成稳健"是最坏的错</li>
 *   <li>**中文标签也能认**：用户和模型都会说"稳健型"，不会说 BALANCED</li>
 * </ol>
 */
class ProfileAbilityTest {

    private static Tool setup(Path homeDir) {
        return new ProfileAbility(new ProfileFacts(new MapProfilePort(homeDir)))
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("setup_profile")).findFirst().orElseThrow();
    }

    private static Tool get(Path homeDir) {
        return new ProfileAbility(new ProfileFacts(new MapProfilePort(homeDir)))
            .toolsFor(AbilityContext.local("CN")).stream()
            .filter(t -> t.name().equals("get_profile")).findFirst().orElseThrow();
    }

    private static InvestorProfile load(Path homeDir) {
        return new MapProfilePort(homeDir).load("local").orElse(null);
    }

    @Test
    void isWriteToolAndNoLongerNeedsActionArg(@TempDir Path homeDir) {
        var t = setup(homeDir);
        assertEquals(Sensitivity.WRITE, t.sensitivity());
        // 旧的 action=start|answer 步进接口已退场
        assertNull(t.spec().parametersSchema().get("properties") instanceof Map<?, ?> m
            ? m.get("action") : "not-a-map", "不应再有 action 参数");
    }

    @Test
    void setupStatuses(@TempDir Path homeDir) throws Exception {
        var t = setup(homeDir);
        assertEquals(ToolStatus.FAILED,
            t.invoke(Map.of("riskTolerance", "乱写")).status());
        assertEquals(ToolStatus.FAILED, t.invoke(Map.of()).status());
        assertEquals(ToolStatus.OK,
            t.invoke(Map.of("riskTolerance", "CONSERVATIVE")).status());
    }

    /** 一句话答完三项 —— 固定问卷脚本接不住，字段式接口可以。 */
    @Test
    void writesMultipleFieldsInOneCall(@TempDir Path homeDir) throws Exception {
        String out = setup(homeDir).invoke(Map.of(
            "riskTolerance", "CONSERVATIVE",
            "horizon", "LONG_TERM",
            "style", "VALUE",
            "totalCapital", 20,
            "maxSinglePosition", 5)).text();

        assertTrue(out.contains("画像已更新"), out);
        var p = load(homeDir);
        assertNotNull(p);
        assertEquals(InvestorProfile.RiskTolerance.CONSERVATIVE, p.riskTolerance());
        assertEquals(InvestorProfile.InvestmentHorizon.LONG_TERM, p.horizon());
        assertEquals(InvestorProfile.InvestmentStyle.VALUE, p.style());
        assertEquals(0, new BigDecimal("20").compareTo(p.totalCapital()));
    }

    /** 部分更新：只改风险，其余保留。 */
    @Test
    void partialUpdateKeepsOtherFields(@TempDir Path homeDir) throws Exception {
        var t = setup(homeDir);
        t.invoke(Map.of("riskTolerance", "CONSERVATIVE", "horizon", "LONG_TERM",
            "totalCapital", 20));

        t.invoke(Map.of("riskTolerance", "AGGRESSIVE"));

        var p = load(homeDir);
        assertEquals(InvestorProfile.RiskTolerance.AGGRESSIVE, p.riskTolerance(), "改的那项生效");
        assertEquals(InvestorProfile.InvestmentHorizon.LONG_TERM, p.horizon(), "没给的不动");
        assertEquals(0, new BigDecimal("20").compareTo(p.totalCapital()), "没给的不动");
    }

    /** 中文标签也认 —— 用户不会说 BALANCED。 */
    @Test
    void acceptsChineseLabels(@TempDir Path homeDir) throws Exception {
        setup(homeDir).invoke(Map.of("riskTolerance", "稳健型", "horizon", "长期", "style", "成长"));
        var p = load(homeDir);
        assertEquals(InvestorProfile.RiskTolerance.BALANCED, p.riskTolerance());
        assertEquals(InvestorProfile.InvestmentHorizon.LONG_TERM, p.horizon());
        assertEquals(InvestorProfile.InvestmentStyle.GROWTH, p.style());
    }

    /** 无法识别 → 报错 + 可选项，**不静默丢弃**。 */
    @Test
    void unknownValueIsExplicitlyRejected(@TempDir Path homeDir) throws Exception {
        String out = setup(homeDir).invoke(Map.of("riskTolerance", "激进型")).text();
        assertTrue(out.contains("无法识别"), out);
        assertTrue(out.contains("CONSERVATIVE"), "要给出可选项: " + out);
        assertNull(load(homeDir), "不得写入任何东西");
    }

    /** 一个字段都没给 → 明确说明，不写空画像。 */
    @Test
    void emptyCallIsRejected(@TempDir Path homeDir) throws Exception {
        String out = setup(homeDir).invoke(Map.of()).text();
        assertTrue(out.contains("没有可写入的字段"), out);
        assertNull(load(homeDir));
    }

    @Test
    void nonPositiveCapitalIsRejected(@TempDir Path homeDir) throws Exception {
        String out = setup(homeDir).invoke(Map.of("totalCapital", -5)).text();
        assertTrue(out.contains("必须为正数"), out);
        assertNull(load(homeDir));
    }

    /** 未设置时 get_profile 要明说，而不是空对象。 */
    @Test
    void getProfileSaysNotSet(@TempDir Path homeDir) throws Exception {
        String out = get(homeDir).invoke(Map.of()).text();
        assertTrue(out.contains("未设置投资画像"), out);
        assertTrue(out.contains("setup_profile"), "要指路: " + out);
        assertTrue(out.contains("单季毛利率失效线：19%"), out);
        assertTrue(out.contains("税负转嫁验证线：50%"), out);
        assertTrue(out.contains("逆向安全边际下限：30%"), out);
        assertTrue(out.contains("必须调用 get_price_history"), out);
    }

    /** 设置后 get_profile 回显。 */
    @Test
    void getProfileEchoesAfterSetup(@TempDir Path homeDir) throws Exception {
        setup(homeDir).invoke(Map.of("riskTolerance", "CONSERVATIVE", "totalCapital", 20));
        String out = get(homeDir).invoke(Map.of()).text();
        assertTrue(out.contains("保守型"), out);
        assertTrue(out.contains("20 万元"), out);
    }

    private static final class MapProfilePort implements UserProfilePort {
        private static final Map<Path, Map<String, InvestorProfile>> STORES = new ConcurrentHashMap<>();
        private final Map<String, InvestorProfile> values;

        MapProfilePort(Path home) {
            values = STORES.computeIfAbsent(home, ignored -> new ConcurrentHashMap<>());
        }

        @Override public void save(InvestorProfile profile) { values.put(profile.userId(), profile); }
        @Override public Optional<InvestorProfile> load(String userId) {
            return Optional.ofNullable(values.get(userId));
        }
        @Override public boolean delete(String userId) { return values.remove(userId) != null; }
        @Override public boolean exists(String userId) { return values.containsKey(userId); }
    }
}
