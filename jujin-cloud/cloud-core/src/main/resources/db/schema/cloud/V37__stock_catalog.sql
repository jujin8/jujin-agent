-- 股票名录 + 富化分类（stocks.jsonl / stock_info.jsonl 的 PG 合并结果）。
CREATE TABLE IF NOT EXISTS cloud_stock (
    code       VARCHAR(32)  PRIMARY KEY,
    name       VARCHAR(128) NOT NULL,
    market     VARCHAR(8)   NOT NULL,
    exchange   VARCHAR(16)  NOT NULL DEFAULT '',
    board      VARCHAR(16)  NOT NULL DEFAULT '',
    area       VARCHAR(64)  NOT NULL DEFAULT '',
    industry   VARCHAR(128) NOT NULL DEFAULT '',
    concepts   TEXT         NOT NULL DEFAULT '[]',
    updated_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_cloud_stock_market_name
    ON cloud_stock(market, name);

CREATE INDEX IF NOT EXISTS idx_cloud_stock_industry
    ON cloud_stock(industry) WHERE industry <> '';
