package com.jujin.agent.ledger;

import com.jujin.agent.storage.port.AccountDatabasePort;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/** 测试用账户库端口：一个临时 SQLite 库模拟所有账户。 */
final class LedgerFakeDatabase implements AccountDatabasePort {
    private final Database database;
    private final Set<String> opened = new LinkedHashSet<>();

    LedgerFakeDatabase(Path file) {
        this.database = Database.create(PoolConfig.defaults("jdbc:sqlite:" + file, "sa", ""));
        for (String sql : SCHEMA.split(";")) {
            if (!sql.isBlank()) database.execute(sql);
        }
    }

    @Override public Database forAccount(String accountId) {
        opened.add(accountId);
        return database;
    }

    @Override public Set<String> openedAccounts() { return Set.copyOf(opened); }

    @Override public void close() { database.close(); }

    private static final String SCHEMA = """
        CREATE TABLE decision_ledger (
            account_id TEXT NOT NULL DEFAULT 'local',
            diagnosis_id TEXT NOT NULL,
            as_of TEXT NOT NULL,
            market TEXT NOT NULL,
            ticker TEXT NOT NULL,
            style TEXT NOT NULL DEFAULT '',
            strategy TEXT NOT NULL DEFAULT '',
            decision TEXT NOT NULL,
            position INTEGER NOT NULL DEFAULT 0,
            confidence REAL,
            horizon_days INTEGER,
            ret_at_horizon REAL,
            excess_at_horizon REAL,
            mae REAL,
            backfilled_at TEXT,
            source TEXT NOT NULL DEFAULT 'diagnosis',
            quality TEXT NOT NULL DEFAULT 'UNKNOWN',
            coverage INTEGER,
            quality_reason TEXT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (account_id, diagnosis_id)
        );
        CREATE TABLE role_verdict (
            account_id TEXT NOT NULL DEFAULT 'local',
            diagnosis_id TEXT NOT NULL,
            role TEXT NOT NULL,
            as_of TEXT NOT NULL,
            market TEXT NOT NULL,
            ticker TEXT NOT NULL,
            stance TEXT NOT NULL,
            summary TEXT,
            horizon_days INTEGER,
            ret_at_horizon REAL,
            direction_hit INTEGER,
            score REAL,
            verdict TEXT,
            ctx_pos_pct REAL,
            ctx_trend20 REAL,
            ctx_mkt_trend20 REAL,
            ctx_vol20 REAL,
            backfilled_at TEXT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (account_id, diagnosis_id, role)
        );
        CREATE TABLE node_attribution (
            account_id TEXT NOT NULL,
            as_of TEXT NOT NULL,
            market TEXT NOT NULL,
            ticker TEXT NOT NULL DEFAULT '',
            style TEXT NOT NULL DEFAULT '',
            node TEXT NOT NULL,
            label TEXT,
            elapsed_ms INTEGER NOT NULL,
            ok INTEGER NOT NULL,
            error TEXT,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            PRIMARY KEY (account_id, as_of, market, ticker, style, node)
        );
        CREATE TABLE invalidation_kinds (
            account_id TEXT NOT NULL,
            kind TEXT NOT NULL,
            n INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (account_id, kind)
        );
        CREATE TABLE playbook_entry (
            account_id TEXT NOT NULL DEFAULT 'local',
            id TEXT NOT NULL,
            role TEXT NOT NULL,
            slice_key TEXT NOT NULL,
            stance TEXT NOT NULL,
            finding TEXT NOT NULL,
            rule TEXT NOT NULL,
            evidence_samples INTEGER NOT NULL DEFAULT 0,
            evidence_hits INTEGER NOT NULL DEFAULT 0,
            evidence_avg_ret REAL,
            case_ids TEXT,
            status TEXT NOT NULL DEFAULT 'candidate',
            version INTEGER NOT NULL DEFAULT 1,
            verify_note TEXT,
            holdout_samples INTEGER,
            holdout_hit_rate REAL,
            created_at TEXT DEFAULT CURRENT_TIMESTAMP,
            verified_at TEXT,
            activated_at TEXT,
            PRIMARY KEY (account_id, id)
        );
        """;
}
