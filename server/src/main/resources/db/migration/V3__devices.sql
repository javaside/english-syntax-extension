ALTER TABLE accounts ADD COLUMN disabled boolean NOT NULL DEFAULT false,
    ADD COLUMN deleted_at timestamptz;

CREATE TABLE devices (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL REFERENCES accounts(public_id),
    client_id text NOT NULL,
    scopes text NOT NULL,
    created_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    revoked boolean NOT NULL DEFAULT false,
    access_hash bytea NOT NULL UNIQUE,
    access_end timestamptz NOT NULL,
    refresh_hash bytea NOT NULL UNIQUE
);
CREATE INDEX devices_account ON devices(account_id);
-- Keep spent digests until the family expires, including after multiple rotations.
CREATE TABLE refresh_history (
    digest bytea PRIMARY KEY,
    device_id uuid NOT NULL REFERENCES devices(id) ON DELETE CASCADE
);
CREATE INDEX refresh_device ON refresh_history(device_id);
