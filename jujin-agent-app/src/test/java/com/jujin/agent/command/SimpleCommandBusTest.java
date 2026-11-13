package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import org.junit.jupiter.api.Test;

import java.util.Map;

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
        var r = bus.execute(AbilityContext.local("CN"), "demo", Map.of("x", "1"));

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
        var r = new SimpleCommandBus().execute(AbilityContext.local("CN"), "nope", Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.message().contains("未知命令"), r.message());
    }

    @Test
    void handlerExceptionBecomesFailedNotOk() {
        var bus = new SimpleCommandBus().register(descriptor("boom"), (ctx, args) -> {
            throw new IllegalStateException("数据库忙");
        });
        var r = bus.execute(AbilityContext.local("CN"), "boom", Map.of());
        assertEquals(ToolStatus.FAILED, r.status());
        assertTrue(r.message().contains("数据库忙"), r.message());
    }
}
