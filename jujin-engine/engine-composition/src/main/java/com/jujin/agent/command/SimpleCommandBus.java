package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandHandler;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.command.CommandResult;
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
        String claimId = null;
        String claimToken = null;
        if (audit != null && entry.descriptor().idempotent()
            && invocation.idempotencyKey() != null) {
            try {
                var claim = audit.claim(invocation.context().accountId(), invocation);
                if (claim instanceof CommandAuditStore.Replay replay) {
                    LOG.info("命令幂等重放 {} key={} origin={}", invocation.commandId(),
                        invocation.idempotencyKey(), invocation.origin());
                    return replay.result();
                }
                if (claim instanceof CommandAuditStore.Busy) {
                    return CommandResult.failed("同一幂等键的命令正在执行，请稍后用同一键重试");
                }
                var acquired = (CommandAuditStore.Acquired) claim;
                claimId = acquired.id();
                claimToken = acquired.token();
            } catch (RuntimeException e) {
                // 幂等占位失败必须 fail-closed：若实际已占位/执行，继续无占位执行会重复副作用。
                LOG.warn("命令幂等占位失败，拒绝执行 {}: {}",
                    invocation.commandId(), e.getMessage());
                return CommandResult.failed("命令幂等状态不可用，本次未执行：" + e.getMessage(),
                    "IDEMPOTENCY_UNAVAILABLE");
            }
        }

        CommandResult result;
        try {
            result = entry.handler.execute(invocation.context(), invocation.args());
            if (result == null) result = CommandResult.failed("命令没有返回结果：" + invocation.commandId());
        } catch (Throwable t) {
            if (t instanceof Error err) {
                // Error 也要收口幂等占位，避免永久 RUNNING；审计失败本身不掩盖 Error。
                if (audit != null) {
                    try {
                        var failed = CommandResult.failed("命令执行异常：" + err,
                            err.getClass().getSimpleName());
                        if (claimId != null) {
                            audit.complete(invocation.context().accountId(), claimId, claimToken, failed);
                        } else {
                            audit.record(invocation.context().accountId(), invocation, failed);
                        }
                    } catch (RuntimeException auditErr) {
                        LOG.warn("命令异常后审计收口失败 {}: {}", invocation.commandId(),
                            auditErr.getMessage());
                    }
                }
                throw err;
            }
            // 执行体失败要保留原因给 UI/模型；不要把异常吞成"成功但没数据"。
            Exception e = (Exception) t;
            LOG.warn("命令执行失败 {}: {}", invocation.commandId(), e.getMessage());
            result = CommandResult.failed("命令执行失败：" + e.getMessage(),
                e.getClass().getSimpleName());
        }
        if (audit != null) {
            try {
                if (claimId != null) {
                    audit.complete(invocation.context().accountId(), claimId, claimToken, result);
                } else {
                    audit.record(invocation.context().accountId(), invocation, result);
                }
            } catch (RuntimeException e) {
                // 审计是旁路，失败不能改变命令结果。
                LOG.warn("命令审计失败（不影响执行） {}: {}", invocation.commandId(), e.getMessage());
            }
        }
        return result;
    }
}
