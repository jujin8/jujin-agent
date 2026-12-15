package com.jujin.agent.http.handlers.runtime;

import com.jujin.agent.command.CommandAuditStore;
import com.jujin.agent.runtime.command.CommandBus;
import com.jujin.agent.runtime.command.CommandDescriptor;
import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandOrigin;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.AbilityContext;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.http.dto.CommandViews;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.http.HttpExchange;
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
        public void handle(HttpExchange ctx) throws Exception {
            var list = new ArrayList<CommandViews.Descriptor>();
            for (var d : commands.descriptors()) {
                list.add(descriptor(d));
            }
            ctx.sendJson(200, new CommandViews.ListResult(list, list.size()));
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
        public void handle(HttpExchange ctx) throws Exception {
            String id = ctx.pathVar("id").orElse("");
            if (id.isBlank()) {
                ctx.sendJson(400, Map.of("error", "缺少命令 id",
                    "code", "INVALID_COMMAND"));
                return;
            }
            var descriptor = commands.descriptors().stream()
                .filter(d -> d.id().equals(id)).findFirst().orElse(null);
            if (descriptor == null) {
                ctx.sendJson(404, Map.of("error", "未知命令：" + id,
                    "code", "COMMAND_NOT_FOUND",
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
                    "code", "COMMAND_NEEDS_APPROVAL",
                    "sensitivity", descriptor.sensitivity().name()));
                return;
            }

            var args = new LinkedHashMap<>(body);
            args.remove("confirm");
            CommandOrigin origin;
            try {
                origin = CommandOrigin.parse(ctx.header("X-JJ-Command-Origin").orElse(null));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage(),
                    "code", "INVALID_COMMAND"));
                return;
            }
            String idempotencyKey = ctx.header("Idempotency-Key").orElse(null);
            if (idempotencyKey != null) {
                idempotencyKey = idempotencyKey.strip();
                if (idempotencyKey.isEmpty()) idempotencyKey = null;
                if (idempotencyKey != null && idempotencyKey.length() > 128) {
                    ctx.sendJson(400, Map.of("error", "Idempotency-Key 不得超过 128 字符",
                        "code", "IDEMPOTENCY_KEY_TOO_LONG"));
                    return;
                }
            }
            AccountContext account = accounts.require();
            var context = new AbilityContext(account.accountId(), account.accountName(),
                account.defaultMarket().name(), AbilityContext.EventSink.NOOP);
            var result = commands.execute(new CommandInvocation(context, id, args,
                origin, idempotencyKey));
            int status = switch (result.status()) {
                case FAILED -> 500;
                case DENIED -> 403;
                case NEEDS_APPROVAL -> 409;
                default -> 200;
            };
            ctx.sendJson(status, new CommandViews.Ran(id,
                origin.name().toLowerCase(java.util.Locale.ROOT),
                result.status().name(), result.message(), result.data(), result.detail()));
        }
    }

    /** `GET /api/commands/audit` —— 当前账户最近的命令审计（Web/TUI/Agent 来源）。 */
    public static final class Audit implements RouteHandler {
        private final CommandAuditStore audit;
        private final RequestAccounts accounts;

        @Inject
        public Audit(CommandAuditStore audit, RequestAccounts accounts) {
            this.audit = audit;
            this.accounts = accounts;
        }

        @Override
        public void handle(HttpExchange ctx) throws Exception {
            int limit = com.jujin.agent.http.support.ApiSupport.intParam(ctx, "limit", 50);
            int offset = com.jujin.agent.http.support.ApiSupport.intParam(ctx, "offset", 0);
            String origin = ctx.queryParam("origin").orElse("").strip();
            if (!origin.isBlank()) {
                try {
                    origin = CommandOrigin.parse(origin).name();
                } catch (IllegalArgumentException e) {
                    ctx.sendJson(400, Map.of("error", e.getMessage(),
                        "code", "INVALID_COMMAND"));
                    return;
                }
            } else {
                origin = null;
            }
            String command = ctx.queryParam("command").orElse("").strip();
            if (command.isBlank()) command = null;
            String status = ctx.queryParam("status").orElse("").strip().toUpperCase(java.util.Locale.ROOT);
            if (!status.isBlank() && !java.util.Set.of(
                    "RUNNING", "OK", "PARTIAL", "FAILED", "NEEDS_APPROVAL", "DENIED").contains(status)) {
                ctx.sendJson(400, Map.of("error", "status 只能是 RUNNING/OK/PARTIAL/FAILED/NEEDS_APPROVAL/DENIED",
                    "code", "INVALID_STATUS"));
                return;
            }
            if (status.isBlank()) status = null;
            String accountId = accounts.id();
            var rows = new ArrayList<CommandViews.AuditRow>();
            for (var e : audit.recent(accountId, limit, offset, origin, command, status)) {
                rows.add(new CommandViews.AuditRow(e.id(), e.commandId(), e.origin(),
                    e.idempotencyKey(), e.status(), e.message(), e.detail(), e.data(),
                    e.createdAt() == null ? null : e.createdAt().toString()));
            }
            long total = audit.count(accountId, origin, command, status);
            int safeOffset = Math.max(0, offset);
            ctx.sendJson(200, new CommandViews.AuditResult(accountId, total,
                Math.max(1, Math.min(200, limit)), safeOffset, rows.size(),
                (long) safeOffset + rows.size() < total, safeOffset + rows.size(), rows));
        }
    }

    private static CommandViews.Descriptor descriptor(CommandDescriptor d) {
        return new CommandViews.Descriptor(d.id(), d.label(), d.description(), d.whenToUse(),
            d.parametersSchema(), d.sensitivity().name(), d.costTier().name(),
            d.idempotent(), d.mayNeedApproval());
    }
}
