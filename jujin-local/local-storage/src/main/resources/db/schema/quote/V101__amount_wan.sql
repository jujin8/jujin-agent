-- V101：成交额单位 元 → 万元（一次性迁移；_migrations_public 账本保证只执行一次）。
--
-- 背景：行情标准统一为「价格不复权真实价 / 成交量手 / 成交额万元」。
-- 注意：V100__init.sql 已被历史库记录 checksum，**不得修改**（注释也不行）；单位说明放这里。
-- 旧库 amt 存的是元，这里整体 ÷10000；新库无数据时无影响。
-- 只改单位、不改数值口径；0 表示"无成交额"，保持 0。
--
-- 自证标记：MigrationRunner 把本文件的所有语句和账本插入放在**同一事务**里，
-- 所以「数据 ÷10000」「账本记录 V101」「app_meta.amount_unit=wan」要么一起生效，
-- 要么一起回滚。启动时用该标记校验数据口径（见 PublicDatabases.validateQuoteUnits），
-- 不靠"迁移应该跑过了"的假设。
-- app_meta 表由 PublicDatabases.migrate() 在运行迁移前创建（DDL 唯一来源 StoreFormat，
-- 与账户私有库共用同一张键值表）；本文件只写标记，不重复建表。
UPDATE bars SET amt = amt / 10000.0 WHERE amt <> 0;

INSERT INTO app_meta (k, v) VALUES ('amount_unit', 'wan')
ON CONFLICT(k) DO UPDATE SET v = excluded.v;
