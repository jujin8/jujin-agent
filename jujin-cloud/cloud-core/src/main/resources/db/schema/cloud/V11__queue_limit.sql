ALTER TABLE cloud_turn_queue_state ADD COLUMN queued INTEGER NOT NULL DEFAULT 0;
UPDATE cloud_turn_queue_state s
SET queued = (SELECT COUNT(*) FROM cloud_turn_queue q
              WHERE q.account_id = s.account_id AND q.session_id = s.session_id);
