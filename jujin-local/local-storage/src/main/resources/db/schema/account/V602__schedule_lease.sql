-- 定时任务多副本租约：认领后记录 owner/过期时间；进程崩溃后其他副本可回收。
ALTER TABLE schedule ADD COLUMN lease_owner VARCHAR(64);
ALTER TABLE schedule ADD COLUMN lease_expires_at INTEGER NOT NULL DEFAULT 0;
