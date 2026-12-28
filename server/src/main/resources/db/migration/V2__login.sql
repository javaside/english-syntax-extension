ALTER TABLE accounts ADD COLUMN public_id uuid NOT NULL DEFAULT gen_random_uuid() UNIQUE;

CREATE TABLE login_codes (
    email text PRIMARY KEY,
    digest bytea NOT NULL,
    sent_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    remaining int NOT NULL DEFAULT 5 CHECK (remaining BETWEEN 0 AND 5)
);

CREATE TABLE login_limits (
    bucket text PRIMARY KEY,
    day date NOT NULL,
    used int NOT NULL
);
CREATE INDEX login_limits_day ON login_limits(day);
CREATE INDEX login_codes_time ON login_codes(sent_at);
