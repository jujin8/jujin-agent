package com.jujin.agent.harness.loop;

import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentCitation;
import com.jujin.agent.runtime.core.AgentContentBlock;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ModelStopReason;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.Evidence;
import com.jujin.agent.storage.evidence.EvidenceAwareAbility;
import com.jujin.agent.storage.evidence.EvidenceLedger;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** chat 轮次也要拿到连续 [E#] 账本，并进入最终 citations。 */
class TurnExecutionEvidenceTest {

    private static Ability evidenceAbility() {
        return new Ability() {
            @Override public String id() { return "web"; }
            @Override public String name() { return "web"; }
            @Override public String description() { return "web"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(); }
        };
    }

    private static Tool evidenceTool() {
        return new Tool() {
            @Override public String name() { return "web_fetch"; }
            @Override public String description() { return "fetch"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.NETWORK; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                // 真实 WebAbility 在工具内部通过同一个 ledger 分配编号；这里模拟它。
                return ToolResult.ok("[E1] 标题\nhttps://a.example\n正文");
            }
        };
    }

    /** AbilityCatalog 必须把同一个账本交给 EvidenceAwareAbility。 */
    private static final class LedgerAbility implements Ability, EvidenceAwareAbility {
        private EvidenceLedger seen;

        @Override public String id() { return "web"; }
        @Override public String name() { return "web"; }
        @Override public String description() { return "web"; }
        @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(); }
        @Override public List<Tool> toolsFor(AbilityContext ctx, EvidenceLedger ledger) {
            seen = ledger;
            var tool = new Tool() {
                @Override public String name() { return "web_fetch"; }
                @Override public String description() { return "fetch"; }
                @Override public Sensitivity sensitivity() { return Sensitivity.NETWORK; }
                @Override public Map<String, Object> parametersSchema() {
                    return Map.of("type", "object", "properties", Map.of());
                }
                @Override public ToolResult invoke(Map<String, Object> args) {
                    var e = ledger.assign(new Evidence("web:search", "标题",
                        "https://a.example", "正文", LocalDate.of(2026, 11, 10),
                        Instant.now(), null, "test", false, "摘要"));
                    return ToolResult.ok("[" + e.id() + "] 标题\nhttps://a.example\n正文");
                }
            };
            return List.of(tool);
        }
    }

    private static AgentModel scripted(AgentReply... replies) {
        var q = new ArrayDeque<>(List.of(replies));
        return new AgentModel() {
            @Override public AgentReply next(List<AgentMessage> h, List<ToolSpec> t) {
                return q.isEmpty() ? AgentReply.finalText("（剧本用尽）") : q.poll();
            }
        };
    }

    @Test
    void providerAndLocalEvidenceWithSameUrlMergeToOneCitationAndKeepEId() throws Exception {
        var localUrlCitation = new AgentCitation("https://a.example", "provider", "");
        var cat = new AbilityCatalog(List.of(new LedgerAbility()));
        var model = scripted(
            AgentReply.calls(AgentReply.call("c1", "web_fetch", Map.of())),
            new AgentReply(List.of(),
                List.of(new AgentContentBlock.Text("看 [E1]",
                    List.of(localUrlCitation))),
                ModelStopReason.END_TURN,
                com.jujin.agent.runtime.core.ModelUsage.empty()));

        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查网页")
            .run(new TurnRunner.Context() {
                @Override public String accountId() { return "local"; }
                @Override public String sessionId() { return "e2"; }
                @Override public boolean cancelled() { return false; }
                @Override public void log(String message) { }
                @Override public AbilityContext.EventSink events() {
                    return AbilityContext.EventSink.NOOP;
                }
                @Override public List<AgentMessage> history() { return List.of(); }
            });

        assertEquals(1, r.finalReply().citations().size(), "同一 URL 只能保留一条");
        assertEquals("E1", r.finalReply().citations().get(0).id(),
            "provider 引用先到也不能丢掉本地 E# 编号");
        assertEquals("https://a.example", r.finalReply().citations().get(0).url());
    }

    @Test
    void chatTurnUsesLedgerAndExposesEvidenceAsCitations() throws Exception {
        var ability = new LedgerAbility();
        var cat = new AbilityCatalog(List.of(ability));
        var providerCitation = new AgentCitation("https://provider.example", "provider", "");
        var model = scripted(
            AgentReply.calls(AgentReply.call("c1", "web_fetch", Map.of())),
            new AgentReply(List.of(),
                List.of(new AgentContentBlock.Text("根据 [E1]，结论是……",
                    List.of(providerCitation))),
                ModelStopReason.END_TURN,
                com.jujin.agent.runtime.core.ModelUsage.empty()));

        var r = new TurnExecution(cat, model, ApprovalPolicy.permissive())
            .body(AccountContext.local(), Market.CN, "查网页")
            .run(new TurnRunner.Context() {
                @Override public String accountId() { return "local"; }
                @Override public String sessionId() { return "e1"; }
                @Override public boolean cancelled() { return false; }
                @Override public void log(String message) { }
                @Override public AbilityContext.EventSink events() {
                    return AbilityContext.EventSink.NOOP;
                }
                @Override public List<AgentMessage> history() { return List.of(); }
            });

        assertNotNull(ability.seen, "证据型能力必须收到本轮账本");
        assertEquals(1, ability.seen.entries().size(), "工具写入的 [E1] 要留在同一账本");
        assertEquals(2, r.citations().size(), "provider 引用 + 本地 E1 都要进最终引用");
        assertEquals(r.citations(), r.finalReply().citations(),
            "Result.citations 与最终 AgentReply.citations 必须同一份");
        assertEquals("根据 [E1]，结论是……", r.finalReply().text());

        var local = r.finalReply().citations().stream()
            .filter(c -> "E1".equals(c.id())).findFirst().orElseThrow();
        assertEquals("https://a.example", local.url());
        assertEquals("标题", local.title());
        assertTrue(r.finalReply().citations().stream()
            .anyMatch(c -> "https://provider.example".equals(c.url())));
    }
}
