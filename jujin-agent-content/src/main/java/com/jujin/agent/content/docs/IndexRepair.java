package com.jujin.agent.content.docs;

import com.jujin.agent.storage.db.AccountDatabasePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 索引修复 —— **显式动作**，不混进只读审计。
 *
 * <p>只做可逆/不丢正文的修复：
 * <ul>
 *   <li>删除迁移遗留的旧 index.jsonl 对象；</li>
 *   <li>把孤儿报告正文补登记为 legacy 索引；</li>
 *   <li>可选清理“索引指向的正文已不存在”的悬空索引行（需显式 prune）；</li>
 * </ul>
 * 正文缺失、哈希/字符数不一致、孤儿文档正文只报告，不自动删除或改写。
 *
 * <p>默认 dry-run；调用方必须显式 `apply=true` 才落变更。
 */
public final class IndexRepair {

    private static final Logger LOG = LoggerFactory.getLogger(IndexRepair.class);

    public record Action(String code, String key, String detail) {}

    public record Result(String accountId, String runId, boolean applied, List<Action> actions,
                         IndexAudit documents, IndexAudit reports) {
        public boolean changed() {
            return !actions.isEmpty();
        }
    }

    /** 已持久化的修复动作。 */
    public record LogEntry(String runId, Instant at, String code, String key, String detail,
                           int remainingIssues) {}

    /** 一页修复记录 + 过滤后的总数。 */
    public record HistoryPage(int total, List<LogEntry> entries) {}

    private final DocumentStore documents;
    private final ReportStore reports;
    private final AccountDatabasePort databases;

    @Inject
    public IndexRepair(DocumentStore documents, ReportStore reports, AccountDatabasePort databases) {
        this.documents = documents;
        this.reports = reports;
        this.databases = databases;
    }

    /** dry-run：只列出计划动作。 */
    public Result plan(String accountId) {
        return repair(accountId, false, false);
    }

    /** 应用安全修复；`pruneDangling=true` 时才删除悬空索引行。 */
    public Result repair(String accountId, boolean apply, boolean pruneDangling) {
        var actions = new ArrayList<Action>();
        actions.addAll(documents.repair(accountId, apply, pruneDangling));
        actions.addAll(reports.repair(accountId, apply, pruneDangling));
        var docAudit = documents.audit(accountId);
        var reportAudit = reports.audit(accountId);
        String runId = UUID.randomUUID().toString();
        int remaining = docAudit.issues().size() + reportAudit.issues().size();
        if (apply && !actions.isEmpty()) {
            record(accountId, runId, actions, remaining);
        }
        return new Result(accountId, runId, apply, List.copyOf(actions), docAudit, reportAudit);
    }

    /** 某账户最近的修复执行记录（按时间倒序；兼容旧调用）。 */
    public List<LogEntry> history(String accountId, int limit) {
        return historyPage(accountId, limit, 0, null).entries();
    }

    /** 分页 + 按动作类型筛选。code 为空表示全部。 */
    public HistoryPage historyPage(String accountId, int limit, int offset, String code) {
        int n = Math.max(1, Math.min(limit, 500));
        int o = Math.max(0, offset);
        String filter = code == null || code.isBlank() ? null : code.strip();
        var db = databases.forAccount(accountId);
        String where = " WHERE account_id = ?" + (filter == null ? "" : " AND action_code = ?");
        Long total = (filter == null
            ? db.query("SELECT COUNT(*) FROM index_repair_log" + where, accountId)
            : db.query("SELECT COUNT(*) FROM index_repair_log" + where, accountId, filter))
            .one(Long.class).orElse(0L);
        String sql = "SELECT run_id, created_at, action_code, object_key, detail, remaining_issues "
            + "FROM index_repair_log" + where
            + " ORDER BY created_at DESC, action_no ASC LIMIT ? OFFSET ?";
        var query = filter == null
            ? db.query(sql, accountId, n, o)
            : db.query(sql, accountId, filter, n, o);
        var entries = query.list(Row.class).stream()
            .map(r -> new LogEntry(r.asString("run_id"),
                Instant.ofEpochMilli(r.asLong("created_at")),
                r.asString("action_code"), r.asString("object_key"), r.asString("detail"),
                r.asInt("remaining_issues") == null ? 0 : r.asInt("remaining_issues")))
            .toList();
        return new HistoryPage(total == null ? 0 : total.intValue(), entries);
    }

    /** 当前账户出现过的动作类型（前端筛选下拉）。 */
    public List<String> actionCodes(String accountId) {
        return databases.forAccount(accountId).query(
                "SELECT DISTINCT action_code FROM index_repair_log WHERE account_id = ? "
                    + "ORDER BY action_code", accountId)
            .list(String.class);
    }

    private void record(String accountId, String runId, List<Action> actions, int remaining) {
        try {
            var db = databases.forAccount(accountId);
            long now = System.currentTimeMillis();
            for (int i = 0; i < actions.size(); i++) {
                Action a = actions.get(i);
                db.execute("INSERT INTO index_repair_log(account_id, run_id, created_at, action_no, "
                        + "applied, action_code, object_key, detail, remaining_issues) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    accountId, runId, now, i, true, a.code(), a.key(), a.detail(), remaining);
            }
        } catch (RuntimeException e) {
            // 记录失败不改变修复结果；下一次审计仍能看到真实索引状态
            LOG.warn("索引修复记录写入失败 {}: {}", accountId, e.getMessage());
        }
    }
}
