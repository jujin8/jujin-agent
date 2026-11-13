-- 文档索引元数据：正文在对象存储，索引落账户库，避免对象 JSONL 读改写丢更新。
CREATE TABLE IF NOT EXISTS document_index (
    account_id   VARCHAR(64)  NOT NULL,
    doc_id       VARCHAR(256) NOT NULL,
    doc_kind     VARCHAR(16)  NOT NULL,
    uri          TEXT,
    title        TEXT,
    sha256       VARCHAR(64)  NOT NULL,
    chars        INTEGER      NOT NULL,
    truncated    INTEGER      NOT NULL DEFAULT 0,
    published_at VARCHAR(32),
    fetched_at   BIGINT       NOT NULL,
    PRIMARY KEY (account_id, doc_id)
);
CREATE INDEX IF NOT EXISTS idx_document_index_fetched
    ON document_index(account_id, fetched_at);
