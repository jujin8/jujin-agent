package com.jujin.agent.web.handler;

import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.web.support.RequestAccounts;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 产品命令 HTTP 适配器 —— **Web/TUI 与 Agent Tool 共用同一个 CommandBus**。
 *
 * <p>执行入口只接受命令 id 与参数；账户来自请求上下文，绝不由 body 指定。
 * 写命令要求显式 {@code confirm:true}（Web 的 Popconfirm / TUI 的显式命令就是这一步），
 * Agent 侧则由已有 Tool 审批闸根据 {@code sensitivity=WRITE} 拦截。
 */
public final class CommandHandlers {

    private CommandHandlers() {}

    /** `GET /api/commands` —— 命令目录（供 Web/TUI 渲染与检查可用性）。 */
    public static final class ListCommands implements RouteHandler {
        private final CommandBus commands;

        @Inject
        public ListCommands(CommandBus commands) {
            this.commands = commands;
        }

        @Override
        public void handle(HttpContext ctx) throws Exception {
            var list = new ArrayList<Map<String, Object>>();
            for (var d : commands.descriptors()) {
                list.add(descriptor(d));
            }
            ctx.sendJson(200, Map.of("commands", list, "count", list.size()));
        }
    }

    /** `POST /api/commands/{id}` —— 执行一个命令。 */
    public static final class RunCommand implements RouteHandler {
        private final CommandBus commands;
        private final RequestAccounts accounts;

        @Inject
        public RunCommand(CommandBus commands, RequestAccounts accounts) {
            this.commands = commands;
            this.accounts = accounts;
        }

        @Override
        @SuppressWarnings("unchecked")
        public void handle(HttpContext ctx) throws Exception {
            String id = ctx.pathVar("id").orElse("");
            if (id.isBlank()) {
                ctx.sendJson(400, Map.of("error", "缺少命令 id"));
                return;
            }
            var descriptor = commands.descriptors().stream()
                .filter(d -> d.id().equals(id)).findFirst().orElse(null);
            if (descriptor == null) {
                ctx.sendJson(404, Map.of("error", "未知命令：" + id,
                    "available", commands.descriptors().stream().map(CommandDescriptor::id).toList()));
                return;
            }

            Map<String, Object> body = ctx.bodyAsJson(Map.class);
            if (body == null) body = Map.of();
            if (descriptor.mayNeedApproval() && !Boolean.TRUE.equals(body.get("confirm"))) {
                ctx.sendJson(409, Map.of(
                    "command", id,
                    "status", ToolStatus.NEEDS_APPROVAL.name(),
                    "error", "命令需要确认：请显式提交 confirm=true",
                    "sensitivity", descriptor.sensitivity().name()));
                return;
            }

            var args = new LinkedHashMap<>(body);
            args.remove("confirm");
            AccountContext account = accounts.require();
            var context = new AbilityContext(account.accountId(), account.accountName(),
                account.defaultMarket().name(), AbilityContext.EventSink.NOOP);
            var result = commands.execute(context, id, args);
            var out = new LinkedHashMap<String, Object>();
            out.put("command", id);
            out.put("origin", "web");
            out.put("status", result.status().name());
            out.put("message", result.message());
            out.put("data", result.data());
            if (result.detail() != null) out.put("detail", result.detail());

            int status = switch (result.status()) {
                case FAILED -> 500;
                case DENIED -> 403;
                case NEEDS_APPROVAL -> 409;
                default -> 200;
            };
            ctx.sendJson(status, out);
        }
    }

    private static Map<String, Object> descriptor(CommandDescriptor d) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", d.id());
        m.put("label", d.label());
        m.put("description", d.description());
        if (!d.whenToUse().isBlank()) m.put("whenToUse", d.whenToUse());
        m.put("parametersSchema", d.parametersSchema());
        m.put("sensitivity", d.sensitivity().name());
        m.put("costTier", d.costTier().name());
        m.put("idempotent", d.idempotent());
        m.put("mayNeedApproval", d.mayNeedApproval());
        return m;
    }
}
