-- 决策账本加"来源"：回测判断与真实诊断判断**不能混**。
--
-- 为什么必须分开：PM 校准用的是"它自己报的置信度"，而回测里的决策来自策略规则，
-- 没有（也不该有）LLM 的自评。混在一起算可靠性曲线，等于拿两种完全不同的东西
-- 去拟合同一条曲线 —— 得到的数字既不能解释也不能用。
-- 注意：这条不是幂等的（SQLite 没有 ADD COLUMN IF NOT EXISTS）。
-- 正常升级路径没问题：迁移器按版本登记，V601 只会跑一次；
-- 连"建于 V600 之前、没有 source 列"的老库也能补上。
-- **唯一的坏态**是「迁移账本丢了但表还在」—— 那时重跑会撞 duplicate column。
-- 那是库损坏态，不在自动修复范围内：手工补登版本号即可。
ALTER TABLE decision_ledger ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'diagnosis';

CREATE INDEX IF NOT EXISTS idx_ledger_source
    ON decision_ledger(account_id, source, as_of);
