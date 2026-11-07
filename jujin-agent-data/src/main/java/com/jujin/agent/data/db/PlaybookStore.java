package com.jujin.agent.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
public final class PlaybookStore {

    private static final Logger LOG = LoggerFactory.getLogger(PlaybookStore.class);

    private static final String DDL = """
        CREATE TABLE IF NOT EXISTS playbook_entry (
            account_id      VARCHAR(64)  NOT NULL DEFAULT 'local',
            id              VARCHAR(64)  NOT NULL,
            role            VARCHAR(32)  NOT NULL,
            slice_key       VARCHAR(64)  NOT NULL,
            stance          VARCHAR(16)  NOT NULL,
            finding         VARCHAR(1024) NOT NULL,
            rule            VARCHAR(1024) NOT NULL,
            evidence_samples INTEGER     NOT NULL DEFAULT 0,
            evidence_hits    INTEGER     NOT NULL DEFAULT 0,
            evidence_avg_ret DOUBLE,
            case_ids        VARCHAR(2048),
            status          VARCHAR(16)  NOT NULL DEFAULT 'candidate',
            version         INTEGER      NOT NULL DEFAULT 1,
            verify_note     VARCHAR(1024),
            holdout_samples INTEGER,
            holdout_hit_rate DOUBLE,
            created_at      TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
            verified_at     TIMESTAMP,
            activated_at    TIMESTAMP,
            PRIMARY KEY (account_id, id)
        )""";

    private static final String IDX_ACTIVE =
        "CREATE INDEX IF NOT EXISTS idx_playbook_active ON playbook_entry(account_id, role, status)";

    public record Entry(String id, String role, String sliceKey, String stance,
                        String finding, String rule,
                        int evidenceSamples, int evidenceHits, Double evidenceAvgRet,
                        String caseIds, String status, int version, String verifyNote,
                        Integer holdoutSamples, Double holdoutHitRate,
                        LocalDateTime createdAt, LocalDateTime verifiedAt,
                        LocalDateTime activatedAt) {
        /** 是否可以作为 prompt 里的"经验"出现（只有 active）。 */
        public boolean injectable() { return "active".equals(status); }
    }

    private final AccountDatabases accounts;
    private final java.util.Set<String> initialized = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Inject
    public PlaybookStore(AccountDatabases accounts) {
        this.accounts = accounts;
        ensureTables(accounts.forAccount(AttributionStore.DEFAULT_ACCOUNT));
    }

    private Database db(String accountId) {
        var d = accounts.forAccount(accountId);
        if (initialized.add(accountId)) ensureTables(d);
        return d;
    }

    private void ensureTables(Database db) {
        db.execute(DDL);
        db.execute(IDX_ACTIVE);
    }

    // ── 写 ──────────────────────────────────────────────────

    /**
     * 新增候选心法（幂等：同 `id` 已存在则**不覆盖**已推进的状态）。
     *
     * @return true = 新增；false = 已存在（保持原状态，避免每次生成都把 rejected 复活）
     */
    public boolean createCandidate(String accountId, Entry e) {
        var db = db(accountId);
        var existing = get(accountId, e.id());
        if (existing != null) return false;
        db.query("INSERT INTO playbook_entry (account_id, id, role, slice_key, stance,"
                + " finding, rule, evidence_samples, evidence_hits, evidence_avg_ret,"
                + " case_ids, status, version)"
                + " VALUES (:a, :id, :role, :slice, :stance, :finding, :rule,"
                + " :n, :hits, :avg, :cases, 'candidate', 1)")
            .param("a", accountId).param("id", e.id()).param("role", e.role())
            .param("slice", e.sliceKey()).param("stance", e.stance())
            .param("finding", e.finding()).param("rule", e.rule())
            .param("n", e.evidenceSamples()).param("hits", e.evidenceHits())
            .param("avg", e.evidenceAvgRet()).param("cases", e.caseIds())
            .execute();
        return true;
    }

    /** 验证结果：通过 → verified；不通过 → rejected（保留，避免重复提同一假设）。 */
    public void recordVerification(String accountId, String id, boolean pass,
                                   String note, Integer holdoutSamples, Double holdoutHitRate) {
        db(accountId).query("UPDATE playbook_entry SET status = :st, verify_note = :note,"
                + " holdout_samples = :hs, holdout_hit_rate = :hr, verified_at = :now"
                + " WHERE account_id = :a AND id = :id AND status = 'candidate'")
            .param("st", pass ? "verified" : "rejected")
            .param("note", note)
            .param("hs", holdoutSamples).param("hr", holdoutHitRate)
            .param("now", LocalDateTime.now())
            .param("a", accountId).param("id", id)
            .execute();
    }

    /** 生效（进 prompt）。只允许 verified → active。 */
    public boolean activate(String accountId, String id) {
        var r = db(accountId).query("UPDATE playbook_entry SET status = 'active',"
                + " activated_at = :now, version = version + 1"
                + " WHERE account_id = :a AND id = :id AND status = 'verified'")
            .param("now", LocalDateTime.now()).param("a", accountId).param("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    /** 停用（active → retired）：心法失效必须能撤回，否则会一直污染判断。 */
    public boolean retire(String accountId, String id, String reason) {
        var r = db(accountId).query("UPDATE playbook_entry SET status = 'retired',"
                + " verify_note = COALESCE(:why, verify_note), version = version + 1"
                + " WHERE account_id = :a AND id = :id AND status = 'active'")
            .param("why", reason).param("a", accountId).param("id", id)
            .execute();
        return r != null && r.rows() > 0;
    }

    // ── 读 ──────────────────────────────────────────────────

    public Entry get(String accountId, String id) {
        return db(accountId).query("SELECT * FROM playbook_entry WHERE account_id = :a AND id = :id")
            .param("a", accountId).param("id", id)
            .one(Row.class).map(PlaybookStore::toEntry).orElse(null);
    }

    public List<Entry> list(String accountId, String status) {
        var sql = new StringBuilder("SELECT * FROM playbook_entry WHERE account_id = :a");
        if (status != null && !status.isBlank()) sql.append(" AND status = :st");
        sql.append(" ORDER BY created_at DESC");
        var q = db(accountId).query(sql.toString()).param("a", accountId);
        if (status != null && !status.isBlank()) q = q.param("st", status);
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

    private static Entry toEntry(Row r) {
        return new Entry(
            r.string("id"), r.string("role"), r.string("slice_key"), r.string("stance"),
            r.string("finding"), r.string("rule"),
            r.integer("evidence_samples") == null ? 0 : r.integer("evidence_samples"),
            r.integer("evidence_hits") == null ? 0 : r.integer("evidence_hits"),
            r.get("evidence_avg_ret", Double.class),
            r.string("case_ids"), r.string("status"),
            r.integer("version") == null ? 1 : r.integer("version"),
            r.string("verify_note"),
            r.integer("holdout_samples"),
            r.get("holdout_hit_rate", Double.class),
            dateTime(r, "created_at"), dateTime(r, "verified_at"), dateTime(r, "activated_at"));
    }
}
