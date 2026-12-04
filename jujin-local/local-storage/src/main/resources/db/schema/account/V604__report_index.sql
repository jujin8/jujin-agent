-- 报告索引元数据：正文在对象存储，索引落账户库。
CREATE TABLE IF NOT EXISTS report_index (
    account_id VARCHAR(64)  NOT NULL,
    report_id  VARCHAR(128) NOT NULL,
    title      TEXT,
    md_key     VARCHAR(512) NOT NULL,
    html_key   VARCHAR(512) NOT NULL,
    indexed    INTEGER      NOT NULL DEFAULT 0,
    created_at BIGINT       NOT NULL,
    PRIMARY KEY (account_id, report_id)
);
CREATE INDEX IF NOT EXISTS idx_report_index_created
    ON report_index(account_id, created_at);
