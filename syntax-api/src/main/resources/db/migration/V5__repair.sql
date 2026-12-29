-- Only the latest parent is redeemable. NULL output means in flight or failed.
CREATE TABLE repair_chain (
    root_id uuid PRIMARY KEY REFERENCES quota_request,
    parent_id uuid NOT NULL UNIQUE REFERENCES quota_request,
    round_no integer NOT NULL CHECK (round_no BETWEEN 0 AND 2),
    expires_at timestamptz NOT NULL,
    sentences bytea NOT NULL,
    output_digest bytea
);
CREATE INDEX repair_expiry ON repair_chain(expires_at);
