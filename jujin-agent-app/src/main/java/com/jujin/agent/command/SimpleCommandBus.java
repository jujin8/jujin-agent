package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandHandler;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.tool.AbilityContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 最小命令总线实现：注册、目录、执行。
 *
 * <p>刻意不在这里做审批/HTTP/账户解析：这些由调用适配器负责，
 * 保证 Agent Tool、Web、TUI 三条路径能共享同一份执行体，而不是复制一套逻辑。
 */
public final class SimpleCommandBus implements CommandBus {

    private static final Logger LOG = LoggerFactory.getLogger(SimpleCommandBus.class);

    private record Entry(CommandDescriptor descriptor, CommandHandler handler) {}

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    /** 可空：测试/纯内存总线不需要审计。 */
    private final CommandAuditStore audit;

    public SimpleCommandBus() {
        this(null);
    }

    public SimpleCommandBus(CommandAuditStore audit) {
        this.audit = audit;
    }

    /** 注册命令；重名直接失败，避免静默覆盖成另一个动作。 */
    public SimpleCommandBus register(CommandDescriptor descriptor, CommandHandler handler) {
        if (descriptor == null) throw new IllegalArgumentException("descriptor 不得为 null");
        if (handler == null) throw new IllegalArgumentException("handler 不得为 null");
        var prev = entries.putIfAbsent(descriptor.id(), new Entry(descriptor, handler));
        if (prev != null) {
            throw new IllegalStateException("命令重名: " + descriptor.id());
        }
        return this;
    }

    @Override
    public List<CommandDescriptor> descriptors() {
        return entries.values().stream().map(Entry::descriptor).toList();
    }

    @Override
    public CommandResult execute(CommandInvocation invocation) {
        var entry = entries.get(invocation.commandId());
        if (entry == null) {
            return CommandResult.failed("未知命令：" + invocation.commandId());
        }

        // 幂等键只对声明 idempotent 的命令生效；同账户+命令+键返回首次结果。
        if (audit != null && entry.descriptor().idempotent()
            && invocation.idempotencyKey() != null) {
            var prior = audit.find(invocation.context().accountId(),
                invocation.commandId(), invocation.idempotencyKey());
            if (prior.isPresent()) {
                LOG.info("命令幂等重放 {} key={} origin={}", invocation.commandId(),
                    invocation.idempotencyKey(), invocation.origin());
                return prior.get();
            }
        }

        CommandResult result;
        try {
            result = entry.handler.execute(invocation.context(), invocation.args());
            if (result == null) result = CommandResult.failed("命令没有返回结果：" + invocation.commandId());
        } catch (Exception e) {
            // 执行体失败要保留原因给 UI/模型；不要把异常吞成"成功但没数据"。
            LOG.warn("命令执行失败 {}: {}", invocation.commandId(), e.getMessage());
            result = CommandResult.failed("命令执行失败：" + e.getMessage(),
                e.getClass().getSimpleName());
        }
        if (audit != null) {
            try {
                audit.record(invocation.context().accountId(), invocation, result);
            } catch (RuntimeException e) {
                // 审计是旁路，失败不能改变命令结果。
                LOG.warn("命令审计失败（不影响执行） {}: {}", invocation.commandId(), e.getMessage());
            }
        }
        return result;
    }

    /** 兼容旧入口：Agent 来源、无幂等键。 */
    @Override
    public CommandResult execute(AbilityContext context, String commandId,
                                 Map<String, Object> args) {
        return execute(new CommandInvocation(context, commandId, args,
            CommandOrigin.AGENT, null));
    }
}
