package com.jujin.agent.ledger.store;

import com.jujin.agent.storage.MarketTime;



import com.jujin.freeway.db.Database;
import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.jujin.agent.storage.model.PlaybookEntry;

/**
 * 复盘手册存储 —— **共享叶子，不跟着任何一个消费者走**。
 *
 * <p>2026-11-10 定下的 store 归属判据：私有 store 跟消费者走（如 {@code ScheduleStore}
 * 已迁到 app 的调度器），但**消费者不止一个时它就不是私有的**。这里有两个消费者、分属两层：
 * <ul>
 *   <li>{@code abilities.support.ledger.PlaybookGenerator} —— 生成复盘手册；</li>
 *   <li>{@code app.web.handler.PlaybookHandlers} —— HTTP 接口。</li>
 * </ul>
 * 跟 abilities 走则 app 要依赖 abilities 内部实现，跟 app 走则 abilities 反向依赖 app ——
 * 两个方向都错。所以它留在 storage，等第三个消费者出现（或它自己长出独立的变更理由）
 * 再像 {@code ledger} 那样切成独立模块。
 *
 * <p>注意 **表结构仍然只在** {@code db/schema/account/V600__init.sql}：
 * store 可以搬家，schema 不能散 —— 这是账户库能被审计的前提。
 */
/**
 * **心法库**（`playbook_entry`）—— 反省沉淀成的可复用规则。
 *
 * <h2>为什么单独一张表</h2>
 * 反思（`DiagnosisMemory.reflection`）是文本，只影响"下次读到时参考一下"。
 * 心法要能：**被引用（进 prompt）**、**被验证（回放/统计闸）**、**被回滚（版本）**。
 * 这三件事都需要结构，不是一段自然语言能承载的。
 *
 * <h2>状态机（只允许单向推进，防"自我进化"乱改）</h2>
 * <pre>
 *   candidate ──verify(通过)──► verified ──activate──► active ──retire──► retired
 *       └──────verify(不通过)──► rejected
 * </pre>
 * 只有 {@code active} 的条目会进 prompt。{@code rejected} 保留是为了**不重复提出同一个假设**。
 *
 * <h2>证据是硬要求</h2>
 * 每条心法必须有 `evidence_samples/hits` 与 `case_ids`（具体哪几次诊断）。
 * 单次反省、单个案例一律进不了心法库 —— 那是自我叙事，不是经验。
 */
public final class PlaybookStore implements com.jujin.agent.storage.port.PlaybookPort, com.jujin.agent.storage.port.PlaybookLifecyclePort {

    private static final Logger LOG = LoggerFactory.getLogger(PlaybookStore.class);


    private final AccountDatabasePort accounts;

    @Inject
    public PlaybookStore(AccountDatabasePort accounts) {
        this.accounts = accounts;
        accounts.forAccount(com.jujin.agent.storage.AccountContext.LOCAL_ID);
    }

    private Database db(String accountId) {
        // 表由迁移保证（db/schema/account/V600__init.sql）
        return accounts.forAccount(accountId);
    }

    // ── 写 ──────────────────────────────────────────────────

    /**
     * 新增候选心法（幂等：同 `id` 已存在则**不覆盖**已推进的状态）。
     *
     * @return true = 新增；false = 已存在（保持原状态，避免每次生成都把 rejected 复活）
     */
    public boolean createCandidate(String accountId, PlaybookEntry e) {
        var db = db(accountId);
        var existing = get(accountId, e.id());
        if (existing != null) return false;
        try {
            db.query("INSERT INTO playbook_entry (account_id, id, role, slice_key, stance,"
                    + " finding, rule, evidence_samples, evidence_hits, evidence_avg_ret,"
                    + " case_ids, status, version)"
                    + " VALUES (:a, :id, :role, :slice, :stance, :finding, :rule,"
                    + " :n, :hits, :avg, :cases, 'candidate', 1)")
                .bind("a", accountId).bind("id", e.id()).bind("role", e.role())
                .bind("slice", e.sliceKey()).bind("stance", e.stance())
                .bind("finding", e.finding()).bind("rule", e.rule())
                .bind("n", e.evidenceSamples()).bind("hits", e.evidenceHits())
                .bind("avg", e.evidenceAvgRet()).bind("cases", e.caseIds())
                .execute();
            return true;
        } catch (RuntimeException ex) {
            // 并发生成同一候选：主键冲突说明另一请求刚插入，按幂等已存在返回 false。
            if (isUniqueViolation(ex)) return false;
            throw ex;
        }
    }

    private static boolean isUniqueViolation(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && (msg.contains("UNIQUE constraint failed")
                    || msg.contains("duplicate key") || msg.contains("Unique index")
                    || msg.toLowerCase(java.util.Locale.ROOT).contains("primary key"))) {
                return true;
            }
            if (t instanceof java.sql.SQLException sql
                    && "23505".equals(sql.getSQLState())) return true;
        }
        return false;
    }

    /** 验证结果：通过 → verified；不通过 → rejected（保留，避免重复提同一假设）。 */
    public void recordVerification(String accountId, String id, boolean pass,
                                   String note, Integer holdoutSamples, Double holdoutHitRate) {
        db(accountId).query("UPDATE playbook_entry SET status = :st, verify_note = :note,"
                + " holdout_samples = :hs, holdout_hit_rate = :hr, verified_at = :now"
                + " WHERE account_id = :a AND id = :id AND status = 'candidate'")
            .bind("st", pass ? "verified" : "rejected")
            .bind("note", note)
            .bind("hs", holdoutSamples).bind("hr", holdoutHitRate)
            .bind("now", MarketTime.now())
            .bind("a", accountId).bind("id", id)
            .execute();
    }

    /** 生效（进 prompt）。只允许 verified → active。 */
    public boolean activate(String accountId, String id) {
        var r = db(accountId).query("UPDATE playbook_entry SET status = 'active',"
                + " activated_at = :now, version = version + 1"
                + " WHERE account_id = :a AND id = :id AND status = 'verified'")
            .bind("now", MarketTime.now()).bind("a", accountId).bind("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    /** 停用（active → retired）：心法失效必须能撤回，否则会一直污染判断。 */
    public boolean retire(String accountId, String id, String reason) {
        var r = db(accountId).query("UPDATE playbook_entry SET status = 'retired',"
                + " verify_note = COALESCE(:why, verify_note), version = version + 1"
                + " WHERE account_id = :a AND id = :id AND status = 'active'")
            .bind("why", reason).bind("a", accountId).bind("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    // ── 读 ──────────────────────────────────────────────────

    public PlaybookEntry get(String accountId, String id) {
        return db(accountId).query("SELECT * FROM playbook_entry WHERE account_id = :a AND id = :id")
            .bind("a", accountId).bind("id", id)
            .one(Row.class).map(PlaybookStore::toEntry).orElse(null);
    }

    public List<PlaybookEntry> list(String accountId, String status) {
        var sql = new StringBuilder("SELECT * FROM playbook_entry WHERE account_id = :a");
        if (status != null && !status.isBlank()) sql.append(" AND status = :st");
        sql.append(" ORDER BY created_at DESC");
        var q = db(accountId).query(sql.toString()).bind("a", accountId);
        if (status != null && !status.isBlank()) q = q.bind("st", status);
        return q.list(Row.class).stream().map(PlaybookStore::toEntry).toList();
    }

    /**
     * **给某个角色注入的心法行**（只有 active）。
     *
     * <p>注入的是"规则 + 它成立的条件"，不是"你上次错了" —— 后者是情绪，
     * 前者才是可执行的知识。
     */
    public List<String> activeLines(String accountId, String role) {
        var out = new ArrayList<String>();
        for (var e : list(accountId, "active")) {
            if (!e.role().equals(role)) continue;
            out.add("【心法 v" + e.version() + "｜" + e.sliceKey() + "】" + e.rule()
                + "（依据：" + e.evidenceSamples() + " 例，命中 " + e.evidenceHits() + "）");
        }
        return out;
    }

    /**
     * TIMESTAMP 读取：SQLite 存的是 `2026-11-07 11:33:55`（空格分隔），
     * 直接 coerce 成 LocalDateTime 会抛 `DateTimeParseException: could not be parsed at index 10`
     * （实测把 `GET /api/playbook` 打成 internal error）。这里两种格式都接受。
     */
    private static LocalDateTime dateTime(Row r, String key) {
        Object raw = r.raw(key);
        if (raw == null) return null;
        if (raw instanceof LocalDateTime dt) return dt;
        String s = String.valueOf(raw).strip();
        if (s.isEmpty()) return null;
        try {
            return LocalDateTime.parse(s.replace(' ', 'T'));
        } catch (RuntimeException e) {
            try {
                return LocalDate.parse(s.substring(0, Math.min(10, s.length()))).atStartOfDay();
            } catch (RuntimeException ignored) {
                return null;
            }
        }
    }

    private static PlaybookEntry toEntry(Row r) {
        return new PlaybookEntry(
            r.asString("id"), r.asString("role"), r.asString("slice_key"), r.asString("stance"),
            r.asString("finding"), r.asString("rule"),
            r.asInt("evidence_samples") == null ? 0 : r.asInt("evidence_samples"),
            r.asInt("evidence_hits") == null ? 0 : r.asInt("evidence_hits"),
            r.get("evidence_avg_ret", Double.class),
            r.asString("case_ids"), r.asString("status"),
            r.asInt("version") == null ? 1 : r.asInt("version"),
            r.asString("verify_note"),
            r.asInt("holdout_samples"),
            r.get("holdout_hit_rate", Double.class),
            dateTime(r, "created_at"), dateTime(r, "verified_at"), dateTime(r, "activated_at"));
    }
}
