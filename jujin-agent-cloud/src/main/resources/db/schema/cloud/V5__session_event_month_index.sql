-- 分区裁剪：记录每个会话实际出现过的月份，读取时只扫这些月分区。
CREATE TABLE IF NOT EXISTS cloud_session_event_month (
    account_id      TEXT NOT NULL,
    session_id      TEXT NOT NULL,
    partition_month VARCHAR(6) NOT NULL,
    PRIMARY KEY (account_id, session_id, partition_month)
);
