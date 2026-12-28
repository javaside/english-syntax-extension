ALTER TABLE quota_active ADD COLUMN paused boolean NOT NULL DEFAULT false,
    ADD COLUMN preload_paused boolean NOT NULL DEFAULT false;
ALTER TABLE quota_request ADD COLUMN client text;
ALTER TABLE quota_attempt ADD COLUMN outcome text,
    ADD COLUMN charged bigint CHECK (charged >= 0),
    ADD COLUMN interrupted_at timestamptz,
    ADD COLUMN reconciled_at timestamptz;
CREATE INDEX quota_due ON quota_request(created_at) WHERE status IN ('RESERVED','DISPATCHED','FALLBACK');
CREATE INDEX quota_interruptions ON quota_attempt(interrupted_at) WHERE interrupted_at IS NOT NULL;
CREATE TABLE quota_pause (account_id uuid PRIMARY KEY, until_at timestamptz NOT NULL);
