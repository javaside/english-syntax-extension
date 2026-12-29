-- Nullable for older rows and calls that never reached server-side validation.
ALTER TABLE quota_request ADD COLUMN trial_valid boolean
    CHECK (trial_valid IS NULL OR trial_model IS NOT NULL);
CREATE INDEX quota_recent_requests ON quota_request(created_at DESC, (sha256(uuid_send(id))) DESC);
