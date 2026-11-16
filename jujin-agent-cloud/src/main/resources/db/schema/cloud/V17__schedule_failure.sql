-- 定时任务连续失败计数：失败退避与自动停用依据（0 = 当前连续失败次数）。
ALTER TABLE cloud_schedule ADD COLUMN failure_count INTEGER NOT NULL DEFAULT 0;
