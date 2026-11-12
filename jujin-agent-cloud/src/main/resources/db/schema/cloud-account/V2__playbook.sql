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
    evidence_avg_ret DOUBLE PRECISION,
    case_ids         VARCHAR(2048),
    status           VARCHAR(16)  NOT NULL DEFAULT 'candidate',
    version          INTEGER      NOT NULL DEFAULT 1,
    verify_note      VARCHAR(1024),
    holdout_samples  INTEGER,
    holdout_hit_rate DOUBLE PRECISION,
    created_at       TIMESTAMP    DEFAULT CURRENT_TIMESTAMP,
    verified_at      TIMESTAMP,
    activated_at     TIMESTAMP,
    PRIMARY KEY (account_id, id)
);
CREATE INDEX IF NOT EXISTS idx_cloud_playbook_active
    ON playbook_entry(account_id, role, status);
