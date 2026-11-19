-- 账户级非密钥配置（模型 / 网关等）。密钥仍走 V609 的 account_secret。
CREATE TABLE IF NOT EXISTS account_setting (
    account_id    VARCHAR(64) NOT NULL,
    setting_key   VARCHAR(64) NOT NULL,
    setting_value TEXT        NOT NULL,
    updated_at    VARCHAR(40) NOT NULL,
    PRIMARY KEY (account_id, setting_key)
);
