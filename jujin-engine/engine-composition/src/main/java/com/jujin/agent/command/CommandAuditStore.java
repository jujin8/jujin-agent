package com.jujin.agent.command;

import com.jujin.agent.runtime.command.CommandInvocation;
import com.jujin.agent.runtime.command.CommandResult;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 命令审计 + 幂等执行占位。
 *
 * <p>不是“先查再执行”：那样两个并发请求会同时 miss，然后都执行写操作。
 * 这里用 `command_audit` 的
 * {@code (account_id, command_id, idempotency_key)} 唯一索引做**原子占位**：
 * 先插入 RUNNING 行，只有一个请求能拿到所有权；其余请求读到 RUNNING（或已完成结果）。
 *
 * <p>占位超过 {@value #STALE_MINUTES} 分钟视为进程崩溃遗留，允许下一次请求接管；
 * 正常命令完成时把同一行改成最终结果，不重复插入。
 */
public final class CommandAuditStore {

    private static final Logger LOG = LoggerFactory.getLogger(CommandAuditStore.class);
    private static final int STALE_MINUTES = 30;
    private static final String RUNNING = "RUNNING";

    /** claim 的结果：拿到执行权 / 已完成可重放 / 正在执行。 */
    public sealed interface Claim permits Acquired, Replay, Busy { }
    public record Acquired(String id, String token) implements Claim {
        public Acquired(String id) { this(id, null); }
    }
    public record Replay(CommandResult result) implements Claim { }
    public record Busy() implements Claim { }

    /** 审计列表的一行（给管理端/排障用）。 */
    public record Entry(String id, String commandId, String origin, String idempotencyKey,
                        String status, String message, String detail,
                        Map<String, Object> data, Instant createdAt) { }

    private final AccountDatabasePort databases;

    @Inject
    public CommandAuditStore(AccountDatabasePort databases) {
        this.databases = databases;
    }

    /**
     * 原子占位：同一账户+命令+键只有一个请求能拿到执行权。
     * 已完成的键直接重放；仍在执行的键返回 Busy。
     */
    public Claim claim(String accountId, CommandInvocation invocation) {
        String id = UUID.randomUUID().toString();
        String now = Instant.now().toString();
        try {
            insertRunning(id, accountId, invocation, now);
            return new Acquired(id, now);
        } catch (RuntimeException conflict) {
            Row row = rowByKey(accountId, invocation.commandId(), invocation.idempotencyKey());
            if (row == null) throw conflict;
            String status = str(row.raw("status"));
            if (!RUNNING.equals(status)) {
                return new Replay(toResult(row));
            }
            String old = str(row.raw("created_at"));
            if (stale(old) && takeOver(accountId, str(row.raw("id")), old, now)) {
                return new Acquired(str(row.raw("id")), now);
            }
            return new Busy();
        }
    }

    /** 完成占位：更新原行，不插入第二条（兼容旧调用，不带 fencing token）。 */
    public void complete(String accountId, String id, CommandResult result) {
        complete(accountId, id, null, result);
    }

    /**
     * 带 fencing token 完成占位：token 是本次占位的 created_at；被 takeover 后旧 worker
     * 的 token 与行不再匹配，条件更新 0 行，不能覆盖新持有者的执行结果。
     */
    public boolean complete(String accountId, String id, String token, CommandResult result) {
        try {
            int rows;
            if (token == null) {
                rows = databases.forAccount(accountId).query("UPDATE command_audit SET status = :st, message = :msg,"
                        + " detail = :detail, data_json = :data, tool_text = :tool,"
                        + " succeeded = :ok, failed = :bad WHERE account_id = :a AND id = :id")
                    .bind("st", result.status().name())
                    .bind("msg", result.message())
                    .bind("detail", result.detail())
                    .bind("data", JsonUtils.toJson(result.data()))
                    .bind("tool", result.toolText())
                    .bind("ok", result.succeeded())
                    .bind("bad", result.failed())
                    .bind("a", accountId)
                    .bind("id", id)
                    .execute().rows();
            } else {
                rows = databases.forAccount(accountId).query("UPDATE command_audit SET status = :st, message = :msg,"
                        + " detail = :detail, data_json = :data, tool_text = :tool,"
                        + " succeeded = :ok, failed = :bad WHERE account_id = :a AND id = :id"
                        + " AND status = :running AND created_at = :token")
                    .bind("st", result.status().name())
                    .bind("msg", result.message())
                    .bind("detail", result.detail())
                    .bind("data", JsonUtils.toJson(result.data()))
                    .bind("tool", result.toolText())
                    .bind("ok", result.succeeded())
                    .bind("bad", result.failed())
                    .bind("a", accountId)
                    .bind("id", id)
                    .bind("running", RUNNING)
                    .bind("token", token)
                    .execute().rows();
                if (rows == 0) {
                    LOG.warn("命令审计占位已失效（被接管/已完成），忽略旧 worker 结果 {}: {}", id, token);
                    return false;
                }
            }
            return rows > 0;
        } catch (RuntimeException e) {
            LOG.warn("命令审计完成写入失败，释放 RUNNING 占位以便幂等键可重试 {}: {}",
                id, e.getMessage());
            // 完成写失败时不能让 RUNNING 行永久挡住同一幂等键；尽力删除该占位，使重试重新执行。
            try {
                if (token == null) {
                    databases.forAccount(accountId).query("DELETE FROM command_audit"
                            + " WHERE account_id = :a AND id = :id AND status = :st")
                        .bind("a", accountId).bind("id", id).bind("st", RUNNING)
                        .execute();
                } else {
                    databases.forAccount(accountId).query("DELETE FROM command_audit"
                            + " WHERE account_id = :a AND id = :id AND status = :st AND created_at = :token")
                        .bind("a", accountId).bind("id", id).bind("st", RUNNING).bind("token", token)
                        .execute();
                }
            } catch (RuntimeException cleanupErr) {
                LOG.warn("命令审计 RUNNING 占位清理失败 {}: {}", id, cleanupErr.getMessage());
            }
            return false;
        }
    }

    /** 非幂等/无键命令：直接写一条完成记录。 */
    public void record(String accountId, CommandInvocation invocation, CommandResult result) {
        try {
            insertCompleted(UUID.randomUUID().toString(), accountId, invocation, result,
                Instant.now().toString());
        } catch (RuntimeException e) {
            LOG.warn("命令审计写入失败（不影响执行） {}: {}", invocation.commandId(), e.getMessage());
        }
    }

    /** 幂等命中：只看已完成行；RUNNING 由 {@link #claim} 处理。 */
    public Optional<CommandResult> find(String accountId, String commandId, String key) {
        if (blank(accountId) || blank(commandId) || blank(key)) return Optional.empty();
        try {
            Row row = databases.forAccount(accountId).query("SELECT status, message, detail, data_json, tool_text,"
                    + " succeeded, failed FROM command_audit"
                    + " WHERE account_id = :a AND command_id = :c AND idempotency_key = :k"
                    + " AND status <> :running ORDER BY created_at DESC LIMIT 1")
                .bind("a", accountId).bind("c", commandId).bind("k", key)
                .bind("running", RUNNING).one(Row.class).orElse(null);
            return row == null ? Optional.empty() : Optional.of(toResult(row));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * 删除某账户早于 cutoff 的审计行。
     *
     * <p>只做按时间的过期清理；RUNNING 行也按时间清，避免崩溃遗留永久占位。
     *
     * @return 实际删除行数；存储异常返回 0（清理任务不应打断其它清理步骤）
     */
    public int purgeOlderThan(String accountId, Instant cutoff) {
        if (blank(accountId) || cutoff == null) return 0;
        try {
            return databases.forAccount(accountId).query(
                    "DELETE FROM command_audit WHERE account_id = :a AND created_at < :cutoff")
                .bind("a", accountId).bind("cutoff", cutoff.toString())
                .execute().rows();
        } catch (RuntimeException e) {
            LOG.warn("命令审计过期清理失败 {}: {}", accountId, e.getMessage());
            return 0;
        }
    }

    /** 当前账户最近的命令审计（旧调用）。 */
    public List<Entry> recent(String accountId, int limit) {
        return recent(accountId, limit, 0, null, null, null);
    }

    /** 当前账户审计，支持来源/命令/状态过滤和 offset。 */
    public List<Entry> recent(String accountId, int limit, int offset,
                              String origin, String commandId, String status) {
        int n = Math.max(1, Math.min(200, limit));
        int off = Math.max(0, offset);
        try {
            var sql = new StringBuilder(
                "SELECT id, command_id, origin, idempotency_key, status, message, detail,"
                    + " data_json, created_at FROM command_audit WHERE account_id = :a");
            var params = new LinkedHashMap<String, Object>();
            params.put("a", accountId);
            appendFilters(sql, params, origin, commandId, status);
            sql.append(" ORDER BY created_at DESC LIMIT :n OFFSET :off");
            var q = databases.forAccount(accountId).query(sql.toString());
            params.forEach(q::bind);
            return q.bind("n", n).bind("off", off).list(Row.class).stream()
                .map(CommandAuditStore::entry).toList();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 与 {@link #recent} 同口径的总数。 */
    public long count(String accountId, String origin, String commandId, String status) {
        try {
            var sql = new StringBuilder(
                "SELECT COUNT(*) FROM command_audit WHERE account_id = :a");
            var params = new LinkedHashMap<String, Object>();
            params.put("a", accountId);
            appendFilters(sql, params, origin, commandId, status);
            var q = databases.forAccount(accountId).query(sql.toString());
            params.forEach(q::bind);
            return q.one(Long.class).orElse(0L);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private void insertRunning(String id, String accountId, CommandInvocation invocation,
                               String now) {
        databases.forAccount(accountId).query("INSERT INTO command_audit "
                + "(id, account_id, command_id, origin, idempotency_key, status, message,"
                + " detail, data_json, tool_text, succeeded, failed, created_at)"
                + " VALUES (:id, :a, :c, :o, :k, :st, NULL, NULL, NULL, NULL, 0, 0, :at)")
            .bind("id", id).bind("a", accountId).bind("c", invocation.commandId())
            .bind("o", invocation.origin().name()).bind("k", invocation.idempotencyKey())
            .bind("st", RUNNING).bind("at", now).execute();
    }

    private void insertCompleted(String id, String accountId, CommandInvocation invocation,
                                 CommandResult result, String now) {
        databases.forAccount(accountId).query("INSERT INTO command_audit "
                + "(id, account_id, command_id, origin, idempotency_key, status, message,"
                + " detail, data_json, tool_text, succeeded, failed, created_at)"
                + " VALUES (:id, :a, :c, :o, :k, :st, :msg, :detail, :data, :tool,"
                + " :ok, :bad, :at)")
            .bind("id", id).bind("a", accountId).bind("c", invocation.commandId())
            .bind("o", invocation.origin().name()).bind("k", invocation.idempotencyKey())
            .bind("st", result.status().name()).bind("msg", result.message())
            .bind("detail", result.detail())
            .bind("data", JsonUtils.toJson(result.data()))
            .bind("tool", result.toolText())
            .bind("ok", result.succeeded()).bind("bad", result.failed())
            .bind("at", now).execute();
    }

    private boolean takeOver(String accountId, String id, String oldCreatedAt, String now) {
        try {
            return databases.forAccount(accountId).query("UPDATE command_audit SET status = :running,"
                    + " created_at = :now, message = NULL, detail = NULL, data_json = NULL,"
                    + " tool_text = NULL, succeeded = 0, failed = 0"
                    + " WHERE account_id = :a AND id = :id AND status = :running AND created_at = :old")
                .bind("running", RUNNING).bind("now", now).bind("a", accountId).bind("id", id)
                .bind("old", oldCreatedAt).execute().rows() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Row rowByKey(String accountId, String commandId, String key) {
        return databases.forAccount(accountId).query("SELECT id, status, message, detail, data_json, tool_text,"
                + " succeeded, failed, created_at FROM command_audit"
                + " WHERE account_id = :a AND command_id = :c AND idempotency_key = :k"
                + " ORDER BY created_at DESC LIMIT 1")
            .bind("a", accountId).bind("c", commandId).bind("k", key)
            .one(Row.class).orElse(null);
    }

    private static void appendFilters(StringBuilder sql, Map<String, Object> params,
                                      String origin, String commandId, String status) {
        if (!blank(origin)) {
            sql.append(" AND origin = :origin");
            params.put("origin", origin);
        }
        if (!blank(commandId)) {
            sql.append(" AND command_id = :command");
            params.put("command", commandId);
        }
        if (!blank(status)) {
            sql.append(" AND status = :status");
            params.put("status", status);
        }
    }

    private static Entry entry(Row row) {
        return new Entry(str(row.raw("id")), str(row.raw("command_id")),
            str(row.raw("origin")), row.raw("idempotency_key") == null ? null
            : str(row.raw("idempotency_key")),
            str(row.raw("status")), str(row.raw("message")),
            row.raw("detail") == null ? null : str(row.raw("detail")),
            parseData(row.raw("data_json")), instant(row.raw("created_at")));
    }

    private static CommandResult toResult(Row row) {
        return new CommandResult(
            ToolStatus.valueOf(str(row.raw("status"))),
            parseData(row.raw("data_json")),
            str(row.raw("message")),
            row.raw("detail") == null ? null : str(row.raw("detail")),
            intOf(row.raw("succeeded")), intOf(row.raw("failed")),
            row.raw("tool_text") == null ? str(row.raw("message"))
                : str(row.raw("tool_text")));
    }

    private static Map<String, Object> parseData(Object raw) {
        if (raw == null || String.valueOf(raw).isBlank()) return Map.of();
        try {
            return JsonUtils.parseObject(String.valueOf(raw)).toMap();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static boolean stale(String createdAt) {
        if (createdAt == null || createdAt.isBlank()) return true;
        try {
            return Instant.parse(createdAt).isBefore(
                Instant.now().minus(Duration.ofMinutes(STALE_MINUTES)));
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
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
