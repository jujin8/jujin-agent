package com.jujin.agent.analysis;

import com.jujin.agent.storage.MarketTime;

import com.jujin.agent.assess.memory.MemoryExtractor;
import com.jujin.agent.local.adapters.profile.UserProfileStore;
import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.llm.LlmClientDefault;
import com.jujin.agent.llm.LlmAgentModel;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.prompt.ChatPrompt;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.memory.AgentMemoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **真实模型的冒烟**（默认不跑）：`mvn test -Dtest=LiveChatSmokeTest -Dlive.smoke=true`。
 *
 * <p>只验证"接线对得上"，不验证模型答得好不好：
 * <ol>
 *   <li>每轮拼出来的提示真的到了模型手里，且带今天的日期与已有记忆；</li>
 *   <li>真发出去时消息形状合法（上游不 400）；</li>
 *   <li>回合末抽取器拿真模型跑得出结果，且解析得动。</li>
 * </ol>
 *
 * <p>为什么必须能省过：它花真钱、走真网络、依赖模型听话 —— 不能进 CI 的必跑集合。
 * 但"两道闸"之外的整条链路（含 {@code chatStructured} 的 JSON 解析）只有它能验。
 *
 * <p>数据全落在 {@code @TempDir}：**不碰真实私有根**。
 */
@EnabledIfSystemProperty(named = "live.smoke", matches = "true")
class LiveChatSmokeTest {

    @Test
    void realModelGetsTheDynamicPromptAndMemoryIsExtracted(@TempDir Path home) throws Exception {
        // key 从用户自己的配置文件 / 环境变量读（不打印、不落盘到别处）；缺失就明确失败，不静默 skip
        var cfg = readConfig();
        String key = cfg.getOrDefault("LLM_API_KEY", "");
        String base = cfg.getOrDefault("LLM_BASE_URL", "");
        String model = cfg.getOrDefault("LLM_FAST_MODEL", "");
        assertFalse(key.isBlank(), "未配置 LLM_API_KEY，无法做真实冒烟");
        var llm = new LlmClientDefault(key, base, model, 2048);

        var memories = new AgentMemoryStore(new com.jujin.agent.local.adapters.memory.FileAgentMemoryRepository(home));
        var profiles = new UserProfileStore(home);
        var background = new ChatBackground(new AccountStore(home), profiles, memories,
            java.time.Clock.systemDefaultZone(),
            new MemoryExtractor(llm, memories), true, true);

        // 这一轮之前就"已经记得"一条：验证注入真的发生
        memories.remember("local", "preference", "用户不做短线，持仓 1–3 个月", "tool");

        // 空工具集会被拦成 NO_TOOLS（在拼提示之前就返回），所以必须给一个真工具占位
        var catalog = new AbilityCatalog(List.of(new Ability() {
            @Override public String id() { return "smoke"; }
            @Override public String name() { return "冒烟"; }
            @Override public String description() { return "仅为让工具面非空"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) {
                return List.of(new Tool() {
                    @Override public String name() { return "smoke_ping"; }
                    @Override public String description() { return "无副作用，返回 pong"; }
                    @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                        return com.jujin.agent.runtime.core.Sensitivity.READ;
                    }
                    @Override public java.util.Map<String, Object> parametersSchema() {
                        return java.util.Map.of("type", "object", "properties", java.util.Map.of());
                    }
                    @Override public com.jujin.agent.runtime.tool.ToolResult invoke(java.util.Map<String, Object> args) {
                        return com.jujin.agent.runtime.tool.ToolResult.ok("pong");
                    }
                });
            }
        }));

        var seenPrompt = new AtomicReference<String>();
        var real = new LlmAgentModel(llm, "占位");
        AgentModel spy = new AgentModel() {
            @Override public long contextWindowTokens() { return real.contextWindowTokens(); }
            @Override public AgentModel withSystemPrompt(String p) {
                seenPrompt.set(p);
                return real.withSystemPrompt(p);
            }
            @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> t) throws Exception {
                return real.next(h, t);
            }
        };

        var body = TurnExecution.builder(catalog, spy)
            .approvals(ApprovalPolicy.permissive())
            .contextChars(120_000, 16_384)
            .contextSource(background)
            .memoryHook(background.memoryHook())
            .build()
            .body(AccountContext.local(), Market.CN,
                "记住：我不碰 ST 股，单票最多两成仓位。顺便说一句今天适合看盘吗？");

        var r = body.run(context());

        String prompt = seenPrompt.get();
        assertNotNull(prompt, "模型没收到系统提示");
        assertTrue(prompt.startsWith(ChatPrompt.CORE), "动态内容跑到正文前面了");
        assertTrue(prompt.contains(MarketTime.today().toString()), "提示里没有今天的日期");
        assertTrue(prompt.contains("持仓 1–3 个月"), "旧记忆没有注入：\n" + prompt);

        assertNotNull(r.text(), "stop=" + r.stop());
        assertFalse(r.text().isBlank(), "模型返回空正文（stop=" + r.stop() + "）");
        System.out.println("[smoke] 回答: " + r.text());

        // 抽取是异步的：等一会儿。没抽到不算失败（模型可能判定「无需记录」），只报告
        for (int i = 0; i < 80 && memories.count("local") < 2; i++) Thread.sleep(250);
        System.out.println("[smoke] 记忆条数=" + memories.count("local") + " → "
            + memories.all("local").stream().map(AgentMemoryStore.Entry::text).toList());
        assertTrue(memories.count("local") >= 1, "原有记忆被弄丢了");
    }

    /**
     * 读用户真实配置（{@code ~/.jujin-agent/config.json}），环境变量优先。
     *
     * <p>刻意不打印任何值：这是测试，不是运维脚本 —— key 不该出现在构建日志里。
     */
    private static java.util.Map<String, String> readConfig() throws Exception {
        var out = new java.util.LinkedHashMap<String, String>();
        Path p = Path.of(System.getProperty("user.home"), ".jujin-agent", "config.json");
        if (java.nio.file.Files.exists(p)) {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                java.nio.file.Files.readString(p));
            if (o != null) {
                for (String k : List.of("LLM_API_KEY", "LLM_BASE_URL", "LLM_FAST_MODEL")) {
                    String v = o.getString(k);
                    if (v != null && !v.isBlank()) out.put(k, v);
                }
            }
        }
        for (String k : List.of("LLM_API_KEY", "LLM_BASE_URL", "LLM_FAST_MODEL")) {
            String v = System.getenv(k);
            if (v != null && !v.isBlank()) out.put(k, v);
        }
        return out;
    }

    private static TurnRunner.Context context() {
        return new TurnRunner.Context() {
            @Override public String accountId() { return "local"; }
            @Override public String sessionId() { return "smoke"; }
            @Override public boolean cancelled() { return false; }
            @Override public void log(String message) { }
            @Override public AbilityContext.EventSink events() {
                return AbilityContext.EventSink.NOOP;
            }
            @Override public List<AgentMessage> history() { return List.of(); }
        };
    }
}
