-- 账户级密钥：只覆盖 LLM / 搜索 / 抓取三类；未配置时回落全局 config.json。
-- 明文存储（与 config.json 同等保护），API 只回掩码。
CREATE TABLE IF NOT EXISTS account_secret (
    account_id   VARCHAR(64) NOT NULL,
    secret_key   VARCHAR(64) NOT NULL,
    secret_value TEXT        NOT NULL,
    updated_at   VARCHAR(40) NOT NULL,
    PRIMARY KEY (account_id, secret_key)
);
