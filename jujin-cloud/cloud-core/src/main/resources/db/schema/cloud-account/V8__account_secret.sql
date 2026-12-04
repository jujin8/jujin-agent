-- 账户级密钥（cloud：共享 Postgres，account_id 即分区）。
-- 只覆盖 LLM / 搜索 / 抓取三类；未配置时回落全局 config.json。
CREATE TABLE IF NOT EXISTS account_secret (
    account_id   VARCHAR(64) NOT NULL,
    secret_key   VARCHAR(64) NOT NULL,
    secret_value TEXT        NOT NULL,
    updated_at   VARCHAR(40) NOT NULL,
    PRIMARY KEY (account_id, secret_key)
);
