package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.effects.ApprovalGrants;
import com.jujin.agent.effects.ApprovalPolicy;
import com.jujin.agent.harness.ability.AbilityCatalog;
import com.jujin.agent.harness.approval.PendingApprovals;
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.InMemoryTurnLeaseStore;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.core.*;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.runtime.tool.*;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 审批 HTTP 入口：pending → decide → 整批 resume；验证路由与真实 TurnFactory 接线。 */
class ApprovalHandlersTest {
    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s-hitl-http";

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
        var n = new AtomicInteger();
        return (h, t) -> n.getAndIncrement() == 0
            ? new AgentReply(List.of(AgentReply.call("c1", "save_report", Map.of())),
                List.of(new AgentContentBlock.Text("准备写")), ModelStopReason.TOOL_USE,
                ModelUsage.empty())
            : AgentReply.finalText("已保存");
    }

    private static void call(com.jujin.freeway.http.route.RouteHandler handler, FakeCtx ctx)
            throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
    }

    @Test
    void pendingAndDecideResumeOverRoutes(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        var hub = new SessionHub(store);
        var executed = new AtomicInteger();
        var turn = new TurnExecution(new AbilityCatalog(List.of(ability(executed))), model(),
            ApprovalPolicy.confirmWrites());
        var runner = new TurnRunner(store, hub, true, 48_000, null, 0, 0,
            new InMemoryTurnLeaseStore());
        var factory = new TurnFactory(runner, new AsyncTurns(runner), turn,
            new ApprovalGrants(), store, new TurnQueue(), 600_000);
        var approvals = new PendingApprovals(store, hub, 600_000);
        var accounts = new RequestAccounts(new AccountStore(dir));

        var first = factory.runInteractive(AccountContext.local(), SID, "写报告", true);
        assertTrue(first.awaitingUser());
        assertTrue(first.turnId() != null && !first.turnId().isBlank(), "暂停轮次也要有 turnId");
        var pending = approvals.pending(ACC, SID).orElseThrow();

        var listCtx = new FakeCtx();
        listCtx.path.put("id", SID);
        call(new SessionApprovalHandlers.PendingApprovalList(approvals, accounts), listCtx);
        assertEquals(200, listCtx.status, listCtx.json);
        assertTrue(listCtx.json.contains(pending.approvalId()), listCtx.json);

        var decideCtx = new FakeCtx();
        decideCtx.path.put("id", SID);
        decideCtx.path.put("approvalId", pending.approvalId());
        decideCtx.body = Map.of("callId", pending.askCalls().get(0).callId(), "granted", true);
        call(new SessionApprovalHandlers.DecideApproval(approvals, factory, accounts), decideCtx);

        assertEquals(200, decideCtx.status, decideCtx.json);
        assertTrue(decideCtx.json.contains("\"resumed\":true"), decideCtx.json);
        assertTrue(decideCtx.json.contains("\"turnId\":\"t_"),
            "resume 必须返回新轮次 id，而不是复用暂停轮: " + decideCtx.json);
        assertFalse(decideCtx.json.contains(first.turnId()),
            "resume 是新的一轮，不能复用暂停轮的 turnId");
        assertEquals(1, executed.get());
        assertTrue(approvals.pending(ACC, SID).isEmpty());
    }

    private static final class FakeCtx {
        final Map<String, String> path = new java.util.HashMap<>();
        Map<String, Object> body = Map.of();
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(path.get((String) a[0]));
                    case "queryParam" -> Optional.empty();
                    case "header" -> Optional.empty();
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = (Integer) a[0];
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> defaultValue(m.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == Optional.class) return Optional.empty();
            return null;
        }
    }
}
