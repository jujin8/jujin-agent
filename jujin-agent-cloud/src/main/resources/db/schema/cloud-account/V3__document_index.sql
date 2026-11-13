CREATE TABLE IF NOT EXISTS document_index (
    account_id   VARCHAR(64)  NOT NULL,
    doc_id       VARCHAR(256) NOT NULL,
    doc_kind     VARCHAR(16)  NOT NULL,
    uri          TEXT,
    title        TEXT,
    sha256       VARCHAR(64)  NOT NULL,
    chars        INTEGER      NOT NULL,
    truncated    BOOLEAN      NOT NULL DEFAULT FALSE,
    published_at VARCHAR(32),
    fetched_at   BIGINT       NOT NULL,
    PRIMARY KEY (account_id, doc_id)
);
CREATE INDEX IF NOT EXISTS idx_document_index_fetched
    ON document_index(account_id, fetched_at);
