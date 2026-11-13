package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.storage.db.AccountDatabases;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 命令审计 + 幂等重放存储。
 *
 * <p>审计不是日志：它要能回答“谁在何时从哪个入口执行了什么、结果如何”。
 * 幂等键只在 descriptor 声明 idempotent 时由 {@link SimpleCommandBus} 使用；
 * 同账户+同命令+同键返回第一次的结果，不重复执行写操作。
 */
public final class CommandAuditStore {

    /** 审计列表的一行（给管理端/排障用）。 */
    public record Entry(String id, String commandId, String origin, String idempotencyKey,
                        ToolStatus status, String message, String detail,
                        Map<String, Object> data, Instant createdAt) { }

    private final AccountDatabases databases;

    @Inject
    public CommandAuditStore(AccountDatabases databases) {
        this.databases = databases;
    }

    /** 幂等命中：同一账户+命令+键返回首次结果。 */
    public Optional<CommandResult> find(String accountId, String commandId, String key) {
        if (accountId == null || accountId.isBlank() || commandId == null
            || commandId.isBlank() || key == null || key.isBlank()) {
            return Optional.empty();
        }
        try {
            var row = databases.forAccount(accountId).query(
                    "SELECT status, message, detail, data_json, tool_text, succeeded, failed"
                        + " FROM command_audit WHERE account_id = :a AND command_id = :c"
                        + " AND idempotency_key = :k ORDER BY created_at DESC LIMIT 1")
                .param("a", accountId).param("c", commandId).param("k", key)
                .one(Row.class).orElse(null);
            if (row == null) return Optional.empty();
            return Optional.of(new CommandResult(
                ToolStatus.valueOf(String.valueOf(row.raw("status"))),
                parseData(row.raw("data_json")),
                str(row.raw("message")),
                row.raw("detail") == null ? null : String.valueOf(row.raw("detail")),
                intOf(row.raw("succeeded")), intOf(row.raw("failed")),
                row.raw("tool_text") == null ? str(row.raw("message"))
                    : String.valueOf(row.raw("tool_text"))));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** 记录一次执行；失败只 WARN，不改变命令结果。 */
    public void record(String accountId, CommandInvocation invocation, CommandResult result) {
        try {
            String id = UUID.randomUUID().toString();
            databases.forAccount(accountId).query("INSERT INTO command_audit "
                    + "(id, account_id, command_id, origin, idempotency_key, status, message,"
                    + " detail, data_json, tool_text, succeeded, failed, created_at)"
                    + " VALUES (:id, :a, :c, :o, :k, :st, :msg, :detail, :data, :tool,"
                    + " :ok, :bad, :at)")
                .param("id", id)
                .param("a", accountId)
                .param("c", invocation.commandId())
                .param("o", invocation.origin().name())
                .param("k", invocation.idempotencyKey())
                .param("st", result.status().name())
                .param("msg", result.message())
                .param("detail", result.detail())
                .param("data", JsonUtils.stringify(result.data()))
                .param("tool", result.toolText())
                .param("ok", result.succeeded())
                .param("bad", result.failed())
                .param("at", Instant.now().toString())
                .execute();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(CommandAuditStore.class)
                .warn("命令审计写入失败（不影响执行） {}: {}", invocation.commandId(), e.getMessage());
        }
    }

    /** 当前账户最近的命令审计（按时间倒序）。 */
    public List<Entry> recent(String accountId, int limit) {
        int n = Math.max(1, Math.min(200, limit));
        try {
            return databases.forAccount(accountId).query(
                    "SELECT id, command_id, origin, idempotency_key, status, message, detail,"
                        + " data_json, created_at FROM command_audit"
                        + " WHERE account_id = :a ORDER BY created_at DESC LIMIT :n")
                .param("a", accountId).param("n", n).list(Row.class).stream()
                .map(CommandAuditStore::entry)
                .toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static Entry entry(Row row) {
        return new Entry(str(row.raw("id")), str(row.raw("command_id")),
            str(row.raw("origin")), row.raw("idempotency_key") == null ? null
            : str(row.raw("idempotency_key")),
            ToolStatus.valueOf(str(row.raw("status"))), str(row.raw("message")),
            row.raw("detail") == null ? null : str(row.raw("detail")),
            parseData(row.raw("data_json")), instant(row.raw("created_at")));
    }

    private static Map<String, Object> parseData(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) return Map.of();
        try {
            return JsonUtils.parseObject(String.valueOf(raw)).toMap();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static int intOf(Object raw) {
        return raw instanceof Number n ? n.intValue() : 0;
    }

    private static Instant instant(Object raw) {
        if (raw == null) return null;
        try { return Instant.parse(String.valueOf(raw)); }
        catch (RuntimeException e) { return null; }
    }
}
