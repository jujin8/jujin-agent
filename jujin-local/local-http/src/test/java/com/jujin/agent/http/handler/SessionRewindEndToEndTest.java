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
import com.jujin.agent.harness.loop.SessionStatusService;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnLeaseStore;
import com.jujin.agent.harness.loop.TurnQueue;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.question.PendingQuestions;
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
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.runtime.session.SessionKey;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * rewind 的端到端路径：真实 TurnRunner/TurnFactory + 真实事件流 + rewind Handler。
 *
 * <p>覆盖租约冲突、重复回退、回退后继续对话三条路径；不启动 HTTP 端口，
 * 但走的是与线上相同的执行器和会话状态，而不是手写事件。
 */
class SessionRewindEndToEndTest {

    private static final String ACC = AccountContext.LOCAL_ID;
    private static final String SID = "s-rewind-e2e";

    private static void call(SessionLifecycleHandlers.Rewind handler, FakeCtx ctx) throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
    }

    @Test
    void leaseConflictBlocksRewriteWhileATurnIsRunning(@TempDir Path dir) throws Exception {
        var f = new Fixture(dir);
        var first = f.run("第一问");
        assertTrue(first.ok(), first.error());
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var running = Thread.ofVirtual().start(() -> f.runner.run(ACC, SID, ctx -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "运行中";
        }, null));
        assertTrue(started.await(5, TimeUnit.SECONDS), "后台轮次必须真正开始");

        var ctx = f.rewind(first.turnId());
        assertEquals(409, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("SESSION_RUNNING"), ctx.json);
        assertTrue(f.store.events(ACC, SID).stream()
            .noneMatch(e -> "message_rewind".equals(e.type())), "冲突时不能写回退标记");

        release.countDown();
        running.join(5_000);
        assertFalse(running.isAlive());
        assertFalse(f.leases.isRunning(SessionKey.of(ACC, SID)), "轮次结束后租约必须释放");
    }

    @Test
    void repeatedRewindKeepsLatestProjectionAndNeverResurrectsOldTurns(@TempDir Path dir) throws Exception {
        var f = new Fixture(dir);
        var first = f.run("第一问");
        var second = f.run("第二问");
        var third = f.run("第三问");
        assertTrue(first.ok() && second.ok() && third.ok());
        assertEquals(6, f.store.messages(ACC, SID).size());

        var r1 = f.rewind(second.turnId());
        assertEquals(200, r1.status, r1.json);
        assertTrue(r1.json.contains("\"hiddenTurns\":1"), r1.json);
        assertEquals(4, f.store.messages(ACC, SID).size());

        var r2 = f.rewind(first.turnId());
        assertEquals(200, r2.status, r2.json);
        assertEquals(2, f.store.messages(ACC, SID).size());

        // 同一目标再回退一次是幂等的：标记可以重复，投影不能把第一/第二轮捞回来。
        var r3 = f.rewind(first.turnId());
        assertEquals(200, r3.status, r3.json);
        assertEquals(2, f.store.messages(ACC, SID).size());
        var markers = f.store.events(ACC, SID).stream()
            .filter(e -> "message_rewind".equals(e.type())).count();
        assertEquals(3, markers, "每次请求都应留下审计标记");
        var visible = f.store.messages(ACC, SID).stream().map(m -> m.text()).toList();
        assertEquals(List.of("第一问", "回答：第一问"), visible);
    }

    @Test
    void conversationContinuesWithOnlyVisibleHistoryAfterRewind(@TempDir Path dir) throws Exception {
        var f = new Fixture(dir);
        var first = f.run("第一问");
        f.run("第二问");
        f.run("第三问");
        assertTrue(first.ok());

        var ctx = f.rewind(first.turnId());
        assertEquals(200, ctx.status, ctx.json);

        var next = f.run("回退后的新问题");
        assertTrue(next.ok(), next.error());
        var history = f.model.lastHistory();
        var text = String.join("|", history.stream().map(AgentMessage::text).toList());
        assertTrue(text.contains("第一问"), text);
        assertFalse(text.contains("第二问"), "被回退的旧轮不能进入下一轮上下文: " + text);
        assertFalse(text.contains("第三问"), "被回退的旧轮不能进入下一轮上下文: " + text);

        // 新回答已落成新的一轮；历史查询仍只包含回退点 + 新对话。
        assertEquals(4, f.store.messages(ACC, SID).size());
        var after = f.store.messages(ACC, SID).stream().map(m -> m.text()).toList();
        assertTrue(after.contains("回退后的新问题"), after.toString());
        assertFalse(after.contains("第二问"), after.toString());
    }

    private static final class Fixture {
        final SessionStore store;
        final SessionHub hub;
        final InMemoryTurnLeaseStore leases;
        final TurnRunner runner;
        final TurnFactory factory;
        final RecordModel model = new RecordModel();
        final SessionLifecycleHandlers.Rewind handler;

        Fixture(Path dir) {
            store = new SessionStore(new FileSessionRepository(dir));
            hub = new SessionHub(store);
            leases = new InMemoryTurnLeaseStore();
            runner = new TurnRunner(store, hub, true, 48_000, null, 0, 0, leases);
            var execution = new TurnExecution(new AbilityCatalog(List.of(ability())), model,
                ApprovalPolicy.permissive());
            var factoryQueue = new TurnQueue();
            factory = new TurnFactory(runner, new AsyncTurns(runner), execution,
                new ApprovalGrants(), store, factoryQueue, 600_000);
            var approvals = new PendingApprovals(store, hub, 600_000);
            var questions = new PendingQuestions(store, hub);
            var status = new SessionStatusService(store, runner, factory, approvals, questions);
            handler = new SessionLifecycleHandlers.Rewind(store, status,
                new RequestAccounts(new AccountStore(dir)), hub, leases);
        }

        com.jujin.agent.harness.loop.TurnFactory.TurnOutcome run(String text) {
            return factory.runInteractive(AccountContext.local(), SID, text, false);
        }

        FakeCtx rewind(String turnId) throws Exception {
            var ctx = new FakeCtx();
            ctx.path.put("id", SID);
            ctx.body = Map.of("throughTurnId", turnId, "reason", "e2e");
            call(handler, ctx);
            return ctx;
        }
    }

    private static Ability ability() {
        return new Ability() {
            @Override public String id() { return "rewind-test"; }
            @Override public String name() { return "rewind-test"; }
            @Override public String description() { return "rewind-test"; }
            @Override public List<Tool> toolsFor(AbilityContext ctx) {
                return List.of(new Tool() {
                    @Override public String name() { return "echo"; }
                    @Override public String description() { return "echo"; }
                    @Override public Sensitivity sensitivity() { return Sensitivity.READ; }
                    @Override public Map<String, Object> parametersSchema() {
                        return Map.of("type", "object", "properties", Map.of());
                    }
                    @Override public ToolResult invoke(Map<String, Object> args) {
                        return ToolResult.ok("ok");
                    }
                });
            }
        };
    }

    /** 记录每轮模型实际看到的历史，同时返回固定格式的文本。 */
    private static final class RecordModel implements AgentModel {
        private final List<List<AgentMessage>> histories = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public AgentModel withDelta(java.util.function.Consumer<String> onDelta) {
            return this;
        }

        @Override public AgentModel withSystemPrompt(String systemPrompt) {
            return this;
        }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            histories.add(List.copyOf(history));
            String last = history.isEmpty() ? "" : history.get(history.size() - 1).text();
            return AgentReply.finalText("回答：" + last);
        }

        List<AgentMessage> lastHistory() {
            return histories.isEmpty() ? List.of() : histories.get(histories.size() - 1);
        }
    }

    private static final class FakeCtx {
        final Map<String, String> path = new HashMap<>();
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
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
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
