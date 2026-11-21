package com.jujin.agent.abilities.system;

import com.jujin.agent.assess.llm.LlmCredentialSource;
import com.jujin.agent.assess.llm.LlmHealth;
import com.jujin.agent.assess.llm.LlmHealthProbe;
import com.jujin.agent.assess.llm.LlmSettingsSource;
import com.jujin.agent.assess.llm.LlmTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.List;
import java.util.Map;

/**
 * 系统状态 —— 让 agent 能回答「模型配置好了吗/现在能不能用」，而不用去翻设置页。
 *
 * <p><b>只读缓存，不主动联网</b>：{@link LlmHealthProbe#peek(String)} 只读 60 秒内的探测结果，
 * 没有缓存就报 {@code UNKNOWN（未探测）}。这样「查健康」不会变成一次隐式的上游请求，
 * 也不会因为工具调用本身消耗额度。
 *
 * <p><b>绝不读取/输出密钥</b>：这里只用 {@link LlmCredentialSource} 判断"有没有配置"，
 * 拿到的是布尔含义；模型/网关来自 {@link LlmSettingsSource}，输出只含 baseUrl 与模型名。
 *
 * <p>为什么不放进 DataOpsAbility：数据运维面向 quote/reference/factor 数据是否够用；
 * 模型健康是运行环境状态，混进去会让"数据"这个能力的语义变模糊。
 */
public final class SystemAbility implements Ability {

    private final LlmHealthProbe probe;
    private final LlmSettingsSource settings;
    private final LlmCredentialSource credentials;

    @Inject
    public SystemAbility(LlmHealthProbe probe, LlmSettingsSource settings,
                         LlmCredentialSource credentials) {
        this.probe = probe;
        this.settings = settings;
        this.credentials = credentials;
    }

    /** 测试/裁剪场景：三个依赖都可为空，工具会明确说明哪些信息不可用。 */
    public SystemAbility() {
        this(null, null, null);
    }

    @Override public String id() { return "system"; }
    @Override public String name() { return "系统状态"; }
    @Override public String description() {
        return "查看模型的配置与健康状态（只读缓存，不主动联网探测，不返回密钥）。";
    }
    @Override public String whenToUse() {
        return "用户问「模型能用吗/为什么诊断不可用/配置好了没」时";
    }

    @Override public List<Tool> toolsFor(AbilityContext ctx) {
        return List.of(modelHealth(ctx.accountId()));
    }

    private Tool modelHealth(String accountId) {
        return new Tool() {
            @Override public String name() { return "get_model_health"; }
            @Override public String description() {
                return "查当前账户的模型健康：是否配置、最近一次探测状态/延迟/详情、fast/deep 模型与网关。"
                    + "\n\n**只读缓存**（探测结果 60 秒内有效）：没有缓存就返回 UNKNOWN（未探测），"
                    + "不会主动发起网络探测；**不返回也不记录任何密钥**。"
                    + "\n\n要触发真实探测，请到设置页测试连接或等待后台健康检查。";
            }
            @Override public String whenToUse() {
                return "用户问「模型配置好了吗/为什么调用失败/现在模型健康吗」时";
            }
            @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.STATIC;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return render(accountId);
            }
        };
    }

    private ToolResult render(String accountId) {
        var sb = new StringBuilder("模型健康（账户 ").append(accountId).append("）\n");

        Boolean configured = null;
        String configuredNote = "";
        if (credentials == null) {
            configuredNote = "未知（凭证源未注入）";
        } else {
            try {
                String key = credentials.resolve(accountId);
                configured = key != null && !key.isBlank();
                configuredNote = configured ? "是" : "否（未取到可用密钥）";
            } catch (RuntimeException e) {
                configuredNote = "未知（读取凭证失败：" + e.getMessage() + "）";
            }
        }
        sb.append("configured：").append(configuredNote).append('\n');

        LlmHealth health;
        try {
            health = probe == null ? null : probe.peek(accountId);
        } catch (RuntimeException e) {
            return ToolResult.failed("读取模型健康缓存失败：" + e.getMessage());
        }
        if (health == null) {
            sb.append("状态：UNKNOWN（未探测或缓存已过期）\n");
            sb.append("详情：无可用探测缓存；本工具不主动联网。\n");
        } else {
            sb.append("状态：").append(health.status())
                .append("（延迟 ").append(health.latencyMs()).append(" ms）\n");
            if (health.detail() != null && !health.detail().isBlank()) {
                sb.append("详情：").append(health.detail()).append('\n');
            }
        }

        sb.append("fast：").append(endpoint(accountId, LlmTier.FAST)).append('\n');
        sb.append("deep：").append(endpoint(accountId, LlmTier.DEEP)).append('\n');
        if (configured != null && !configured && health != null && health.status() != LlmHealth.Status.UNKNOWN) {
            sb.append("注意：未取到密钥，但存在健康缓存 —— 可能是配置变更前的旧结果，保存配置后会失效。\n");
        }
        sb.append("说明：只读缓存（60 秒内有效）、不主动联网探测；输出不含密钥。");
        return ToolResult.ok(sb.toString());
    }

    private String endpoint(String accountId, LlmTier tier) {
        if (settings == null) return "未注入（裁剪/测试场景）";
        try {
            var e = settings.resolve(accountId, tier);
            if (e == null) return "未配置";
            String model = e.model() == null || e.model().isBlank() ? "未配置" : e.model();
            String baseUrl = e.baseUrl() == null || e.baseUrl().isBlank() ? "未配置" : e.baseUrl();
            return "模型 " + model + "｜网关 " + baseUrl;
        } catch (RuntimeException ex) {
            return "解析失败：" + ex.getMessage();
        }
    }
}
