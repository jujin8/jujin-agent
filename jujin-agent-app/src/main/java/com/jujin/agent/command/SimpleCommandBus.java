package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandHandler;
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
    public CommandResult execute(AbilityContext context, String commandId,
                                 Map<String, Object> args) {
        var entry = entries.get(commandId);
        if (entry == null) {
            return CommandResult.failed("未知命令：" + commandId);
        }
        try {
            var result = entry.handler.execute(context, args == null ? Map.of() : args);
            return result == null ? CommandResult.failed("命令没有返回结果：" + commandId) : result;
        } catch (Exception e) {
            // 执行体失败要保留原因给 UI/模型；不要把异常吞成"成功但没数据"。
            LOG.warn("命令执行失败 {}: {}", commandId, e.getMessage());
            return CommandResult.failed("命令执行失败：" + e.getMessage(), e.getClass().getSimpleName());
        }
    }
}
