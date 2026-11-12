-- cloud 共享账户库 schema（Postgres）。仅归因/判责表；定时任务走 cloud_schedule。
CREATE TABLE IF NOT EXISTS node_attribution (
    account_id  VARCHAR(64) NOT NULL,
    as_of       DATE NOT NULL,
    market      VARCHAR(8) NOT NULL,
    ticker      VARCHAR(16) NOT NULL DEFAULT '',
    style       VARCHAR(32) NOT NULL DEFAULT '',
    node        VARCHAR(64) NOT NULL,
    label       VARCHAR(128),
    elapsed_ms  INTEGER NOT NULL,
    ok          INTEGER NOT NULL,
    error       VARCHAR(512),
    created_at  TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, as_of, market, ticker, style, node)
);
CREATE INDEX IF NOT EXISTS idx_cloud_node_attr_asof
    ON node_attribution(account_id, as_of, node);

CREATE TABLE IF NOT EXISTS decision_ledger (
    account_id        VARCHAR(64) NOT NULL DEFAULT 'local',
    diagnosis_id      VARCHAR(64) NOT NULL,
    as_of             DATE NOT NULL,
    market            VARCHAR(8) NOT NULL,
    ticker            VARCHAR(16) NOT NULL,
    style             VARCHAR(32) NOT NULL DEFAULT '',
    strategy          VARCHAR(32) NOT NULL DEFAULT '',
    decision          VARCHAR(16) NOT NULL,
    position          INTEGER NOT NULL DEFAULT 0,
    confidence        DOUBLE PRECISION,
    horizon_days      INTEGER,
    ret_at_horizon    DOUBLE PRECISION,
    excess_at_horizon DOUBLE PRECISION,
    mae               DOUBLE PRECISION,
    backfilled_at     TIMESTAMP,
    source            VARCHAR(16) NOT NULL DEFAULT 'diagnosis',
    created_at        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, diagnosis_id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_ledger_asof
    ON decision_ledger(account_id, as_of, ticker);
CREATE INDEX IF NOT EXISTS idx_cloud_ledger_pending
    ON decision_ledger(account_id, backfilled_at, as_of);
CREATE INDEX IF NOT EXISTS idx_cloud_ledger_source
    ON decision_ledger(account_id, source, as_of);

CREATE TABLE IF NOT EXISTS role_verdict (
    account_id        VARCHAR(64) NOT NULL DEFAULT 'local',
    diagnosis_id      VARCHAR(64) NOT NULL,
    role              VARCHAR(32) NOT NULL,
    as_of             DATE NOT NULL,
    market            VARCHAR(8) NOT NULL,
    ticker            VARCHAR(16) NOT NULL,
    stance            VARCHAR(16) NOT NULL,
    summary           VARCHAR(512),
    horizon_days      INTEGER,
    ret_at_horizon    DOUBLE PRECISION,
    direction_hit     BOOLEAN,
    score             DOUBLE PRECISION,
    verdict           VARCHAR(16),
    ctx_pos_pct       DOUBLE PRECISION,
    ctx_trend20       DOUBLE PRECISION,
    ctx_mkt_trend20   DOUBLE PRECISION,
    ctx_vol20         DOUBLE PRECISION,
    backfilled_at     TIMESTAMP,
    created_at        TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (account_id, diagnosis_id, role)
);
CREATE INDEX IF NOT EXISTS idx_cloud_role_pending
    ON role_verdict(account_id, backfilled_at, as_of);
CREATE INDEX IF NOT EXISTS idx_cloud_role_stats
    ON role_verdict(account_id, role, stance);

CREATE TABLE IF NOT EXISTS invalidation_kinds (
    account_id VARCHAR(64) NOT NULL,
    kind       VARCHAR(32) NOT NULL,
    n          INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (account_id, kind)
);
