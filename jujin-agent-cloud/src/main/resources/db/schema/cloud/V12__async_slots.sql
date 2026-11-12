CREATE TABLE IF NOT EXISTS cloud_async_slot (
    slot_no     INTEGER PRIMARY KEY,
    owner       VARCHAR(128),
    expires_at  BIGINT NOT NULL DEFAULT 0
);
INSERT INTO cloud_async_slot(slot_no, owner, expires_at) VALUES (0, NULL, 0) ON CONFLICT DO NOTHING;
INSERT INTO cloud_async_slot(slot_no, owner, expires_at) VALUES (1, NULL, 0) ON CONFLICT DO NOTHING;
