ALTER TABLE cloud_schedule ADD COLUMN lease_owner VARCHAR(64);
ALTER TABLE cloud_schedule ADD COLUMN lease_expires_at BIGINT NOT NULL DEFAULT 0;
