package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.jujin.agent.local.storage.db.AccountDatabases;

import static org.junit.jupiter.api.Assertions.*;

/** 命令总线的最小契约：目录稳定、重名失败、异常不伪装成成功。 */
class SimpleCommandBusTest {

    private static CommandDescriptor descriptor(String id) {
        return new CommandDescriptor(id, "标签", "说明", "何时用",
            Map.of("type", "object"), Sensitivity.READ, CostTier.FREE, true);
    }

    @Test
    void registersAndExecutes() {
        var bus = new SimpleCommandBus()
            .register(descriptor("demo"), (ctx, args) ->
                CommandResult.ok(Map.of("account", ctx.accountId(), "echo", args.get("x")),
                    "完成"));

        assertEquals(1, bus.descriptors().size());
        var r = bus.execute(new CommandInvocation(AbilityContext.local("CN"), "demo",
            Map.of("x", "1"), CommandOrigin.AGENT, null));

        assertEquals(ToolStatus.OK, r.status());
        assertEquals("local", r.data().get("account"));
        assertEquals("1", r.data().get("echo"));
        assertEquals("完成", r.toToolResult().text());
    }

    @Test
    void duplicateNameFailsInsteadOfSilentlyReplacing() {
        var bus = new SimpleCommandBus().register(descriptor("demo"),
            (ctx, args) -> CommandResult.ok(Map.of(), "a"));
        assertThrows(IllegalStateException.class, () -> bus.register(descriptor("demo"),
            (ctx, args) -> CommandResult.ok(Map.of(), "b")));
    }

    @Test
    void unknownCommandIsFailureWithReason() {
        var r = new SimpleCommandBus().execute(new CommandInvocation(AbilityContext.local("CN"),
            "nope", Map.of(), CommandOrigin.AGENT, null));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.message().contains("未知命令"), r.message());
    }

    @Test
    void handlerExceptionBecomesFailedNotOk() {
        var bus = new SimpleCommandBus().register(descriptor("boom"), (ctx, args) -> {
            throw new IllegalStateException("数据库忙");
        });
        var r = bus.execute(new CommandInvocation(AbilityContext.local("CN"), "boom",
            Map.of(), CommandOrigin.AGENT, null));
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.message().contains("数据库忙"), r.message());
    }
    @Test
    void idempotentKeyReplaysWithoutExecutingTwice(@TempDir Path dir) {
        var db = new AccountDatabases(dir);
        try {
            var calls = new AtomicInteger();
            var bus = new SimpleCommandBus(new CommandAuditStore(db));
            bus.register(descriptor("demo"), (ctx, args) -> {
                calls.incrementAndGet();
                return CommandResult.ok(Map.of("n", calls.get()), "ok");
            });
            var ctx = AbilityContext.local("CN");
            var first = new CommandInvocation(ctx, "demo", Map.of("x", "1"),
                CommandOrigin.WEB, "same-key");
            var second = new CommandInvocation(ctx, "demo", Map.of("x", "1"),
                CommandOrigin.TUI, "same-key");

            assertEquals(1, bus.execute(first).data().get("n"));
            assertEquals(1, bus.execute(second).data().get("n"), "同键必须复用首次结果");
            assertEquals(1, calls.get(), "handler 只能执行一次");

            var other = new CommandInvocation(ctx, "demo", Map.of("x", "2"),
                CommandOrigin.AGENT, "other-key");
            assertEquals(2, bus.execute(other).data().get("n"));
            assertEquals(2, calls.get());
        } finally {
            db.close();
        }
    }

    @Test
    void concurrentSameKeyExecutesOnce(@TempDir Path dir) throws Exception {
        var db = new AccountDatabases(dir);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var calls = new AtomicInteger();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var bus = new SimpleCommandBus(new CommandAuditStore(db));
            bus.register(descriptor("demo"), (ctx, args) -> {
                calls.incrementAndGet();
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                return CommandResult.ok(Map.of("n", calls.get()), "ok");
            });
            var ctx = AbilityContext.local("CN");
            var first = new CommandInvocation(ctx, "demo", Map.of(),
                CommandOrigin.WEB, "race-key");
            var second = new CommandInvocation(ctx, "demo", Map.of(),
                CommandOrigin.TUI, "race-key");

            var f1 = CompletableFuture.supplyAsync(() -> bus.execute(first), executor);
            assertTrue(entered.await(3, TimeUnit.SECONDS), "第一个请求应进入 handler");
            var busy = bus.execute(second);
            assertEquals(ToolStatus.FAILED, busy.status());
            assertTrue(busy.message().contains("正在执行"), busy.message());

            release.countDown();
            var r1 = f1.get(5, TimeUnit.SECONDS);
            assertEquals(ToolStatus.OK, r1.status());
            assertEquals(1, calls.get(), "并发同键只能执行一次");

            var replay = bus.execute(second);
            assertEquals(ToolStatus.OK, replay.status());
            assertEquals(1, replay.data().get("n"), "后到的同键请求重放首次结果");
            assertEquals(1, calls.get());
        } finally {
            executor.close();
            db.close();
        }
    }

}
