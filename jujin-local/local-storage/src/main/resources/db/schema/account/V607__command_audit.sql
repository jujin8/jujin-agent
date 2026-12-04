-- 命令审计 + 幂等重放：谁（Web/TUI/Agent）在何时执行了什么、结果如何。
CREATE TABLE IF NOT EXISTS command_audit (
    id              VARCHAR(36) PRIMARY KEY,
    account_id      VARCHAR(64) NOT NULL,
    command_id      VARCHAR(64) NOT NULL,
    origin          VARCHAR(16) NOT NULL,
    idempotency_key VARCHAR(128),
    status          VARCHAR(16) NOT NULL,
    message         VARCHAR(512),
    detail          VARCHAR(512),
    data_json       TEXT,
    tool_text       TEXT,
    succeeded       INTEGER NOT NULL DEFAULT 0,
    failed          INTEGER NOT NULL DEFAULT 0,
    created_at      VARCHAR(40) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_command_audit_recent
    ON command_audit(account_id, created_at);
CREATE UNIQUE INDEX IF NOT EXISTS idx_command_audit_idem
    ON command_audit(account_id, command_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;
