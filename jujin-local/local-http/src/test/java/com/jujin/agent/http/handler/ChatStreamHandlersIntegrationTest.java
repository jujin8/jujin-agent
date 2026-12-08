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
import com.jujin.agent.harness.loop.AsyncTurns;
import com.jujin.agent.harness.loop.TurnExecution;
import com.jujin.agent.harness.loop.TurnFactory;
import com.jujin.agent.harness.loop.TurnRunner;
import com.jujin.agent.harness.session.SessionHub;
import com.jujin.agent.runtime.core.AgentMessage;
import com.jujin.agent.runtime.core.AgentModel;
import com.jujin.agent.runtime.core.AgentReply;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.runtime.tool.Ability;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.sse.SseEmitter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** 真跑一轮：入口 → TurnFactory → 事件旁路 → SSE。 */
class ChatStreamHandlersIntegrationTest {

    @Test
    void streamsTextAndFinishesThroughRealTurnFactory(@TempDir Path home) throws Exception {
        var store = new SessionStore(new FileSessionRepository(home));
        var runner = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(runner);
        var model = new StreamingModel();
        var catalog = new AbilityCatalog(List.of(ability()));
        var base = new TurnExecution(catalog, model, ApprovalPolicy.permissive());
        var turns = new TurnFactory(runner, async, base, new ApprovalGrants(), store);
        var handler = new ChatStreamHandlers.Stream(
            turns, runner, new RequestAccounts(new AccountStore(home)));

        var output = new ByteArrayOutputStream();
        var ctx = new Ctx(output);
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ctx.proxy());
            return null;
        });

        var sse = output.toString(StandardCharsets.UTF_8);
        assertTrue(sse.contains("event: turn_start"), sse);
        assertTrue(sse.contains("event: content_block_start"), sse);
        assertTrue(sse.contains("流式答"), sse);
        assertTrue(sse.contains("event: content_block_stop"), sse);
        assertTrue(sse.contains("event: turn_end"), sse);
        assertTrue(sse.contains("\"stopReason\":\"end_turn\""), sse);
        var sseTurn = java.util.regex.Pattern.compile("\"turnId\":\"(t_[^\"]+)\"")
            .matcher(sse);
        assertTrue(sseTurn.find(), "SSE 必须带 turnId: " + sse);
        String turnId = sseTurn.group(1);
        var messages = store.messages("local", "main");
        assertEquals(2, messages.size());
        assertTrue(messages.stream().allMatch(m -> turnId.equals(m.turnId())),
            "落盘消息必须复用 SSE 的同一个 turnId: " + messages);
        var events = store.events("local", "main");
        assertTrue(events.stream().filter(e -> !"turn_bill".equals(e.type()))
            .allMatch(e -> turnId.equals(e.data().get("turnId"))),
            "本轮所有会话事件必须复用 SSE 的同一个 turnId: " + events);
    }


    @Test
    void clientDisconnectCancelsTheTurn(@TempDir Path home) throws Exception {
        var store = new SessionStore(new FileSessionRepository(home));
        var runner = new TurnRunner(store, new SessionHub(store));
        var async = new AsyncTurns(runner);
        var model = new BlockingModel();
        var catalog = new AbilityCatalog(List.of(ability()));
        var base = new TurnExecution(catalog, model, ApprovalPolicy.permissive());
        var turns = new TurnFactory(runner, async, base, new ApprovalGrants(), store);
        var handler = new ChatStreamHandlers.Stream(
            turns, runner, new RequestAccounts(new AccountStore(home)));

        var output = new ByteArrayOutputStream();
        var ctx = new Ctx(output);
        var future = Thread.ofVirtual().start(() -> {
            try {
                RequestContext.call(RequestAccount.local("local"), () -> {
                    handler.handle(ctx.proxy());
                    return null;
                });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        await(output, "event: content_block_delta");
        ctx.emitter.complete();
        model.release.countDown();
        future.join(5_000);

        assertFalse(future.isAlive(), "断开后 handler 必须退出");
        awaitStopped(runner, "local", "main");
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("event: turn_end"),
            "客户端已经断开，不应再补一个 turn_end");
    }

    private static void await(ByteArrayOutputStream output, String needle) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (output.toString(StandardCharsets.UTF_8).contains(needle)) return;
            Thread.sleep(10);
        }
        fail("没有等到 SSE 事件: " + needle + "\n" + output.toString(StandardCharsets.UTF_8));
    }

    private static void awaitStopped(TurnRunner runner, String account, String session)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (!runner.isRunning(account, session)) return;
            Thread.sleep(10);
        }
        assertFalse(runner.isRunning(account, session), "取消后本轮必须收尾");
    }

    private static final class BlockingModel implements AgentModel {
        private final CountDownLatch release;
        private Consumer<String> delta;

        BlockingModel() {
            this(new CountDownLatch(1));
        }

        private BlockingModel(CountDownLatch release) {
            this.release = release;
        }

        @Override public AgentModel withDelta(Consumer<String> onDelta) {
            var next = new BlockingModel(release);
            next.delta = onDelta;
            return next;
        }

        @Override public AgentModel withSystemPrompt(String systemPrompt) {
            return this;
        }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            if (delta != null) delta.accept("开始");
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return AgentReply.finalText("应该被取消");
        }
    }

    private static Ability ability() {
        return new Ability() {
            @Override public String id() { return "test"; }
            @Override public String name() { return "test"; }
            @Override public String description() { return "test"; }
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

    private static final class StreamingModel implements AgentModel {
        private Consumer<String> delta;

        @Override public AgentModel withDelta(Consumer<String> onDelta) {
            var next = new StreamingModel();
            next.delta = onDelta;
            return next;
        }

        @Override public AgentModel withSystemPrompt(String systemPrompt) {
            return this;
        }

        @Override public AgentReply next(List<AgentMessage> history, List<ToolSpec> tools) {
            if (delta != null) delta.accept("流式答");
            return AgentReply.finalText("流式答");
        }
    }

    private static final class Ctx {
        private final ByteArrayOutputStream output;
        private volatile SseEmitter emitter;

        Ctx(ByteArrayOutputStream output) {
            this.output = output;
        }

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "header" -> switch ((String) a[0]) {
                        case "X-Agent-Protocol" -> Optional.of("1");
                        case "Accept" -> Optional.of("text/event-stream");
                        case "Content-Type" -> Optional.of("application/json");
                        case "X-Request-Id" -> Optional.of("req_test");
                        default -> Optional.empty();
                    };
                    case "bodyAsJson" -> Map.of("sessionId", "main", "message", "你好");
                    case "setHeader" -> p;
                    case "sse" -> emitter = new SseEmitter(output, 0);
                    case "isCommitted" -> false;
                    case "toString" -> "Ctx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        }
    }
}
