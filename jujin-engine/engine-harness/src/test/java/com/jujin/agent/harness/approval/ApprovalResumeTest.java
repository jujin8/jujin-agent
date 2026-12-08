package com.jujin.agent.harness.approval;

import com.jujin.agent.session.InMemorySessionRepository;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.InMemoryTurnLeaseStore;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.core.*;
import com.jujin.agent.runtime.tool.*;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 第一次轮询挂起，决策后 resume 原 tool call，最终回答只执行一次。 */
class ApprovalResumeTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s-resume";

    private static Ability ability(AtomicInteger executed) {
        var tool = new Tool() {
            @Override public String name() { return "save_report"; }
            @Override public String description() { return "写报告"; }
            @Override public Sensitivity sensitivity() { return Sensitivity.WRITE; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                executed.incrementAndGet();
                return ToolResult.ok("saved");
            }
        };
        return new Ability() {
            @Override public String id() { return "report"; }
            @Override public String name() { return "report"; }
            @Override public String description() { return "report"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) { return List.of(tool); }
        };
    }

    private static AgentModel model() {
        var call = new AtomicInteger();
        return (history, tools) -> call.getAndIncrement() == 0
            ? new AgentReply(List.of(AgentReply.call("c1", "save_report", Map.of())),
                List.of(new AgentContentBlock.Text("准备写报告")),
                ModelStopReason.TOOL_USE, ModelUsage.empty())
            : AgentReply.finalText("报告已保存");
    }

    @Test
    void pendingThenResumeExecutesApprovedCall(@TempDir Path dir) {
        var store = new SessionStore(new InMemorySessionRepository());
        var hub = new SessionHub(store);
        var executed = new AtomicInteger();
        var turn = new TurnExecution(new AbilityCatalog(List.of(ability(executed))), model(),
            ApprovalPolicy.confirmWrites());
        var runner = new TurnRunner(store, hub, true, 48_000, null, 0, 0,
            new InMemoryTurnLeaseStore());
        var factory = new TurnFactory(runner, new AsyncTurns(runner), turn,
            new ApprovalGrants(), store, new TurnQueue(), 600_000);
        var approvals = new PendingApprovals(store, hub, 600_000);

        var first = factory.runInteractive(AccountContext.local(), SID, "写报告", true);

        assertTrue(first.ok(), first.error());
        assertTrue(first.awaitingUser(), "HITL 应进入等待审批");
        assertEquals(0, executed.get(), "pending 前不能执行工具");
        var pending = approvals.pending(ACC, SID).orElseThrow();
        assertEquals(1, pending.askCalls().size());

        // 待审批期间不能开新回合，也不能把新输入写进历史。
        var blocked = factory.runInteractive(AccountContext.local(), SID, "换个问题", true);
        assertFalse(blocked.ok());
        assertEquals(com.jujin.agent.harness.loop.RejectReason.APPROVAL_PENDING,
            blocked.reason());
        assertTrue(store.messages(ACC, SID).stream().noneMatch(m ->
            "换个问题".equals(m.text())), "未处理审批期间的新输入不能落盘");

        var decision = approvals.decide(ACC, SID, pending.approvalId(),
            pending.askCalls().get(0).callId(), true);
        assertTrue(decision.ok(), decision.outcome().name());
        var resumed = factory.resumeApproval(AccountContext.local(), SID,
            decision.snapshot(), true);

        assertTrue(resumed.ok(), resumed.error());
        assertEquals("报告已保存", resumed.text());
        assertEquals(1, executed.get(), "resume 只能执行一次");
        assertTrue(store.events(ACC, SID).stream()
            .anyMatch(e -> "approval_requested".equals(e.type())));
    }
}
