package com.jujin.agent.harness.loop;

import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.evidence.Evidence;
import com.jujin.agent.storage.evidence.EvidenceAwareAbility;
import com.jujin.agent.storage.evidence.EvidenceLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** chat 的 [E#] 必须跨轮递增，不能每轮重新从 E1 开始。 */
class SessionEvidenceSequenceTest {

    private static final class SourceAbility implements Ability, EvidenceAwareAbility {
        final AtomicInteger calls = new AtomicInteger();

        @Override public String id() { return "web"; }
        @Override public String name() { return "web"; }
        @Override public String description() { return "web"; }
        @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(); }

        @Override public List<Tool> toolsFor(AbilityContext ctx, EvidenceLedger ledger) {
            return List.of(new Tool() {
                @Override public String name() { return "web_fetch"; }
                @Override public String description() { return "fetch"; }
                @Override public Sensitivity sensitivity() { return Sensitivity.NETWORK; }
                @Override public Map<String, Object> parametersSchema() {
                    return Map.of("type", "object", "properties", Map.of());
                }
                @Override public ToolResult invoke(Map<String, Object> args) {
                    int n = calls.incrementAndGet();
                    var e = ledger.assign(new Evidence("web:search", "标题" + n,
                        "https://a.example/" + n, "正文", null, Instant.now(), null,
                        "test", false, null));
                    return ToolResult.ok("[" + e.id() + "] 标题" + n + "\nhttps://a.example/" + n);
                }
            });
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

    private static TurnExecution.Result runTurn(TurnRunner runner, TurnExecution turn,
                                               AtomicReference<TurnExecution.Result> out) {
        var result = runner.run("local", "s", ctx -> {
            var r = turn.body(AccountContext.local(), Market.CN, "查").run(ctx);
            out.set(r);
            return r;
        }, null);
        assertTrue(result.ok(), result.error());
        return out.get();
    }

    @Test
    void evidenceIdsContinueAcrossChatTurns(@TempDir Path dir) throws Exception {
        var store = new SessionStore(dir);
        var hub = new SessionHub(store);
        var runner = new TurnRunner(store, hub);
        var source = new SourceAbility();
        var catalog = new AbilityCatalog(List.of(source));
        var first = new AtomicReference<TurnExecution.Result>();
        var second = new AtomicReference<TurnExecution.Result>();

        var turn1 = new TurnExecution(catalog, scripted(
            AgentReply.calls(AgentReply.call("c1", "web_fetch", Map.of())),
            AgentReply.finalText("第一轮 [E1]")), ApprovalPolicy.permissive());
        var r1 = runTurn(runner, turn1, first);
        assertEquals("E1", r1.finalReply().citations().get(0).id());
        runner.recorderFor("local", "s").message("assistant", r1.text(),
            r1.finalReply().citations());

        // 模拟重启：换一个 store/runner，仍从事件流里的上一轮 E1 继续
        var reopenedStore = new SessionStore(dir);
        var reopenedRunner = new TurnRunner(reopenedStore, new SessionHub(reopenedStore));
        var turn2 = new TurnExecution(catalog, scripted(
            AgentReply.calls(AgentReply.call("c2", "web_fetch", Map.of())),
            AgentReply.finalText("第二轮 [E2]")), ApprovalPolicy.permissive());
        var r2 = runTurn(reopenedRunner, turn2, second);

        assertEquals("E2", r2.finalReply().citations().get(0).id(),
            "第二轮必须接着上一轮的 E1，而不是重新从 E1 开始");
        assertEquals(2, source.calls.get());
    }
}
