-- 账户私有库（store/accounts/<id>/account.db）—— 全部账户级表。
--
-- 2026-11-09：从"各 Store 在 Java 里 CREATE TABLE + 运行时 ALTER 补列"迁到这里。
-- 迁移前的问题：建表分散在三个 Store、列升级靠启动时 PRAGMA 自省 + ALTER，
-- 而账户库没有迁移账本，于是"这个库是哪一版 schema"无从判断。
--
-- 全部 CREATE 都是 IF NOT EXISTS：老库（表已存在）执行本迁移是无害的 no-op，
-- 只是把该库登记进 `_migrations_public` 账本。
--
-- 注意：本文件是账户库 DDL 的**唯一来源**。不要在 Java 里再写 CREATE/ALTER。

-- ── 归因与判责（AttributionStore）───────────────────────────────

CREATE TABLE IF NOT EXISTS node_attribution (
    account_id  VARCHAR(64)  NOT NULL,
    as_of       DATE         NOT NULL,
    market      VARCHAR(8)   NOT NULL,
    ticker      VARCHAR(16)  NOT NULL DEFAULT '',
    style       VARCHAR(32)  NOT NULL DEFAULT '',
    node        VARCHAR(64)  NOT NULL,
    label       VARCHAR(128),
    elapsed_ms  INTEGER      NOT NULL,
    ok          INTEGER      NOT NULL,
    error       VARCHAR(512),
    created_at  TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, as_of, market, ticker, style, node)
);

CREATE INDEX IF NOT EXISTS idx_node_attr_asof
    ON node_attribution(account_id, as_of, node);

CREATE TABLE IF NOT EXISTS decision_ledger (
    account_id          VARCHAR(64)  NOT NULL DEFAULT 'local',
    diagnosis_id        VARCHAR(64)  NOT NULL,
    as_of               DATE         NOT NULL,
    market              VARCHAR(8)   NOT NULL,
    ticker              VARCHAR(16)  NOT NULL,
    style               VARCHAR(32)  NOT NULL DEFAULT '',
    strategy            VARCHAR(32)  NOT NULL DEFAULT '',
    decision            VARCHAR(16)  NOT NULL,
    position            INTEGER      NOT NULL DEFAULT 0,
    confidence          DOUBLE,
    horizon_days        INTEGER,
    ret_at_horizon      DOUBLE,
    excess_at_horizon   DOUBLE,
    mae                 DOUBLE,
    backfilled_at       TIMESTAMP,
    created_at          TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, diagnosis_id)
);

CREATE INDEX IF NOT EXISTS idx_ledger_asof
    ON decision_ledger(account_id, as_of, ticker);
CREATE INDEX IF NOT EXISTS idx_ledger_pending
    ON decision_ledger(account_id, backfilled_at, as_of);

CREATE TABLE IF NOT EXISTS role_verdict (
    account_id        VARCHAR(64)  NOT NULL DEFAULT 'local',
    diagnosis_id      VARCHAR(64)  NOT NULL,
    role              VARCHAR(32)  NOT NULL,
    as_of             DATE         NOT NULL,
    market            VARCHAR(8)   NOT NULL,
    ticker            VARCHAR(16)  NOT NULL,
    stance            VARCHAR(16)  NOT NULL,
    summary           VARCHAR(512),
    horizon_days      INTEGER,
    ret_at_horizon    DOUBLE,
    direction_hit     BOOLEAN,
    score             DOUBLE,
    verdict           VARCHAR(16),
    -- 情境（只用 as_of 当时的数据算，回填时写；不偷看未来）
    ctx_pos_pct       DOUBLE,   -- 收盘在 250 日区间的位置 0–100
    ctx_trend20       DOUBLE,   -- 个股 20 日涨跌幅
    ctx_mkt_trend20   DOUBLE,   -- 基准（沪深300）20 日涨跌幅
    ctx_vol20         DOUBLE,   -- 个股 20 日收益率标准差
    backfilled_at     TIMESTAMP,
    created_at        TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, diagnosis_id, role)
);

CREATE INDEX IF NOT EXISTS idx_role_pending
    ON role_verdict(account_id, backfilled_at, as_of);
CREATE INDEX IF NOT EXISTS idx_role_stats
    ON role_verdict(account_id, role, stance);

CREATE TABLE IF NOT EXISTS invalidation_kinds (
    account_id  VARCHAR(64)  NOT NULL,
    kind        VARCHAR(32)  NOT NULL,
    n           INTEGER      NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, kind)
);

-- ── 心法库（PlaybookStore）─────────────────────────────────────

CREATE TABLE IF NOT EXISTS playbook_entry (
    account_id       VARCHAR(64)  NOT NULL DEFAULT 'local',
    id               VARCHAR(64)  NOT NULL,
    role             VARCHAR(32)  NOT NULL,
    slice_key        VARCHAR(64)  NOT NULL,
    stance           VARCHAR(16)  NOT NULL,
    finding          VARCHAR(1024) NOT NULL,
    rule             VARCHAR(1024) NOT NULL,
    evidence_samples INTEGER      NOT NULL DEFAULT 0,
    evidence_hits    INTEGER      NOT NULL DEFAULT 0,
    evidence_avg_ret DOUBLE,
    case_ids         VARCHAR(2048),
    status           VARCHAR(16)  NOT NULL DEFAULT 'candidate',
    version          INTEGER      NOT NULL DEFAULT 1,
    verify_note      VARCHAR(1024),
    holdout_samples  INTEGER,
    holdout_hit_rate DOUBLE,
    created_at       TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    verified_at      TIMESTAMP,
    activated_at     TIMESTAMP,
    PRIMARY KEY (account_id, id)
);

CREATE INDEX IF NOT EXISTS idx_playbook_active
    ON playbook_entry(account_id, role, status);

-- ── 定时任务（ScheduleStore）───────────────────────────────────

CREATE TABLE IF NOT EXISTS schedule (
    id           TEXT PRIMARY KEY,
    account_id   TEXT NOT NULL,
    name         TEXT NOT NULL,
    prompt       TEXT NOT NULL,
    cron         TEXT NOT NULL,
    next_fire_at INTEGER NOT NULL DEFAULT 0,
    paused       INTEGER NOT NULL DEFAULT 0,
    created_at   INTEGER NOT NULL,
    last_fired_at INTEGER NOT NULL DEFAULT 0,
    last_status  TEXT,
    last_error   TEXT,
    -- 触发前置条件：ALWAYS / DATA_CHANGED
    condition    TEXT NOT NULL DEFAULT 'ALWAYS',
    -- 结果无变化时是否静默（不打扰、不计入"新结果"）
    silent_when_unchanged INTEGER NOT NULL DEFAULT 1,
    -- 上次结果的指纹（仅记录，用于排查"两次输出是否同一份"）
    last_result_hash TEXT,
    -- 上次运行时的数据指纹 —— 前置条件与静默判定都用它
    last_data_signature TEXT
);

CREATE INDEX IF NOT EXISTS idx_schedule_due
    ON schedule(paused, next_fire_at);

CREATE TABLE IF NOT EXISTS schedule_run (
    id          TEXT PRIMARY KEY,
    schedule_id TEXT NOT NULL,
    fired_at    INTEGER NOT NULL,
    finished_at INTEGER NOT NULL DEFAULT 0,
    ok          INTEGER NOT NULL DEFAULT 0,
    result_text TEXT,
    error       TEXT,
    -- running / ok / failed / skipped / interrupted
    status      TEXT NOT NULL DEFAULT 'running',
    -- 运行期心跳：僵尸判定靠它，而不是靠"跑了多久"
    heartbeat_at INTEGER NOT NULL DEFAULT 0,
    -- 结果与上次无实质差异 → 静默（仍有产出，只是不打扰）
    silent      INTEGER NOT NULL DEFAULT 0,
    skipped_reason TEXT
);

CREATE INDEX IF NOT EXISTS idx_run_schedule
    ON schedule_run(schedule_id, fired_at);
