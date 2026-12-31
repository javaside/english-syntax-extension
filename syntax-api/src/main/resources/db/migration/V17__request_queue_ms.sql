ALTER TABLE quota_request ADD COLUMN queue_ms bigint CHECK (queue_ms >= 0);
