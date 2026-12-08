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
import com.jujin.agent.command.SimpleCommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 命令 HTTP 适配：目录、确认闸、账户来自请求上下文。 */
class CommandHandlersTest {

    private static final class FakeCtx {
        final Map<String, String> pathVars = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        Map<String, Object> body = Map.of();
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(),
                new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "pathVar" -> Optional.ofNullable(pathVars.get((String) a[0]));
                    case "header" -> Optional.ofNullable(headers.get((String) a[0]));
                    case "bodyAsJson" -> body;
                    case "sendJson" -> {
                        status = (int) a[0];
                        json = com.jujin.freeway.commons.json.JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> defaultValue(m.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> t) {
            if (t == boolean.class) return false;
            if (t == int.class) return 0;
            if (t == long.class) return 0L;
            if (t == Optional.class) return Optional.empty();
            return null;
        }
    }

    private static CommandDescriptor descriptor() {
        return new CommandDescriptor("ledger_backfill", "回填", "测试命令", "测试",
            Map.of("type", "object"), Sensitivity.WRITE, CostTier.FREE, true);
    }

    @Test
    void listsCommands(@TempDir Path dir) throws Exception {
        var bus = new SimpleCommandBus().register(descriptor(),
            (ctx, args) -> CommandResult.ok(Map.of(), "ok"));
        var ctx = new FakeCtx();
        new CommandHandlers.ListCommands(bus).handle(ctx.proxy());

        assertEquals(200, ctx.status);
        assertTrue(ctx.json.contains("\"count\":1"), ctx.json);
        assertTrue(ctx.json.contains("\"id\":\"ledger_backfill\""), ctx.json);
        assertTrue(ctx.json.contains("\"mayNeedApproval\":true"), ctx.json);
    }

    @Test
    void writeCommandRequiresExplicitConfirmation(@TempDir Path dir) throws Exception {
        var bus = new SimpleCommandBus().register(descriptor(),
            (ctx, args) -> CommandResult.ok(Map.of(), "ok"));
        var handler = new CommandHandlers.RunCommand(bus, new RequestAccounts(new AccountStore(dir)));
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "ledger_backfill");

        handle(handler, ctx);

        assertEquals(409, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("NEEDS_APPROVAL"), ctx.json);
    }

    @Test
    void confirmedCommandExecutesWithRequestAccount(@TempDir Path dir) throws Exception {
        var seen = new java.util.concurrent.atomic.AtomicReference<String>();
        var argsSeen = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
        var bus = new SimpleCommandBus().register(descriptor(), (ctx, args) -> {
            seen.set(ctx.accountId());
            argsSeen.set(args);
            return CommandResult.ok(Map.of("filled", 1), "完成");
        });
        var handler = new CommandHandlers.RunCommand(bus, new RequestAccounts(new AccountStore(dir)));
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "ledger_backfill");
        ctx.body = Map.of("confirm", true, "today", "2026-11-13");

        handle(handler, ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertEquals("local", seen.get());
        assertEquals("2026-11-13", argsSeen.get().get("today"));
        assertFalse(argsSeen.get().containsKey("confirm"), "confirm 是传输层字段，不能传给命令");
        assertTrue(ctx.json.contains("\"status\":\"OK\""), ctx.json);
    }

    @Test
    void originAndIdempotencyKeyComeFromHeaders(@TempDir Path dir) throws Exception {
        var bus = new SimpleCommandBus().register(descriptor(),
            (ctx, args) -> CommandResult.ok(Map.of(), "ok"));
        var handler = new CommandHandlers.RunCommand(bus, new RequestAccounts(new AccountStore(dir)));
        var ctx = new FakeCtx();
        ctx.pathVars.put("id", "ledger_backfill");
        ctx.body = Map.of("confirm", true);
        ctx.headers.put("X-JJ-Command-Origin", "tui");
        ctx.headers.put("Idempotency-Key", "key-123");

        handle(handler, ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("\"origin\":\"tui\""), ctx.json);
    }

    private static void handle(RouteHandler handler, FakeCtx ctx) throws Exception {
        RequestContext.call(RequestAccount.local("local"), () -> {
            handler.handle(ctx.proxy());
            return null;
        });
    }
}
