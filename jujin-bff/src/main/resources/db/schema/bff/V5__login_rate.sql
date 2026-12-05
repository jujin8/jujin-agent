CREATE TABLE IF NOT EXISTS bff_login_rate (
    bucket TEXT PRIMARY KEY,
    window_start BIGINT NOT NULL,
    count INT NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_bff_login_rate_window
    ON bff_login_rate(window_start);
