-- Schema audit hardening: object audit columns + query-path indexes.
-- Historical rows may have NULL updated_at/content_type; backfill before NOT NULL.
UPDATE cloud_object SET content_type = '' WHERE content_type IS NULL;
UPDATE cloud_object SET updated_at = CURRENT_TIMESTAMP WHERE updated_at IS NULL;
ALTER TABLE cloud_object ALTER COLUMN content_type SET NOT NULL;
ALTER TABLE cloud_object ALTER COLUMN updated_at SET NOT NULL;

UPDATE cloud_object_archive SET content_type = '' WHERE content_type IS NULL;
ALTER TABLE cloud_object_archive ALTER COLUMN content_type SET NOT NULL;

-- PK (bucket, object_key) already covers this exact prefix.
DROP INDEX IF EXISTS idx_cloud_object_prefix;
CREATE INDEX IF NOT EXISTS idx_cloud_object_updated_at
    ON cloud_object(updated_at);

-- Session list is account-scoped and updated_at DESC.
CREATE INDEX IF NOT EXISTS idx_cloud_session_account_updated
    ON cloud_session(account_id, updated_at DESC);

-- Scheduler: due scan, account list, run history and zombie sweep.
CREATE INDEX IF NOT EXISTS idx_cloud_schedule_due
    ON cloud_schedule(account_id, paused, next_fire_at);
CREATE INDEX IF NOT EXISTS idx_cloud_schedule_account_created
    ON cloud_schedule(account_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_cloud_schedule_run_history
    ON cloud_schedule_run(account_id, schedule_id, fired_at DESC);
CREATE INDEX IF NOT EXISTS idx_cloud_schedule_run_zombie
    ON cloud_schedule_run(account_id, status, heartbeat_at);
CREATE INDEX IF NOT EXISTS idx_cloud_scheduler_run_job_started
    ON cloud_scheduler_run(job, started_at DESC);

-- Account directory: list order and user lookup.
CREATE INDEX IF NOT EXISTS idx_cloud_account_user
    ON cloud_account(user_id);
CREATE INDEX IF NOT EXISTS idx_cloud_account_updated
    ON cloud_account(updated_at DESC);

-- PK (account_id, session_id, seq) already covers this exact prefix.
DROP INDEX IF EXISTS idx_cloud_session_event_order;
