-- No implicit provider prices, free allowance or active policy.
CREATE TABLE quota_policy (
    version bigint PRIMARY KEY CHECK (version > 0),
    site_limit bigint NOT NULL CHECK (site_limit > 0),
    account_limit bigint NOT NULL CHECK (account_limit > 0),
    chat_limit bigint NOT NULL CHECK (chat_limit BETWEEN 1 AND account_limit),
    input_rate bigint NOT NULL CHECK (input_rate > 0),
    output_rate bigint NOT NULL CHECK (output_rate > 0),
    hidden_rate bigint NOT NULL CHECK (hidden_rate > 0),
    output_max bigint NOT NULL CHECK (output_max > 0),
    hidden_max bigint NOT NULL CHECK (hidden_max >= 0),
    micros_per_point bigint NOT NULL CHECK (micros_per_point > 0)
);
CREATE TABLE quota_active (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    version bigint NOT NULL REFERENCES quota_policy
);
CREATE TABLE quota_bucket (
    day date NOT NULL,
    kind text NOT NULL CHECK (kind IN ('SITE','ACCOUNT','CHAT')),
    owner uuid NOT NULL,
    used bigint NOT NULL DEFAULT 0 CHECK (used >= 0),
    reserved bigint NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    PRIMARY KEY(day,kind,owner)
);
CREATE TABLE quota_request (
    id uuid PRIMARY KEY,
    -- Independent audit identifiers: account/device cleanup must not cascade into the journal.
    account_id uuid NOT NULL,
    device_id uuid NOT NULL,
    idem_key uuid NOT NULL,
    task text NOT NULL,
    template_version integer NOT NULL,
    digest bytea NOT NULL,
    policy_version bigint NOT NULL REFERENCES quota_policy,
    reserved_day date NOT NULL,
    created_at timestamptz NOT NULL,
    micros bigint NOT NULL CHECK (micros > 0),
    points bigint NOT NULL CHECK (points > 0),
    status text NOT NULL DEFAULT 'RESERVED',
    usage bigint NOT NULL DEFAULT 0 CHECK (usage >= 0),
    UNIQUE(account_id,idem_key)
);
CREATE TABLE quota_attempt (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES quota_request,
    ordinal integer NOT NULL CHECK (ordinal IN (1,2)),
    dispatched_at timestamptz NOT NULL,
    dispatch_day date NOT NULL,
    micros bigint NOT NULL CHECK (micros > 0),
    UNIQUE(request_id,ordinal)
);
CREATE TABLE quota_entry (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES quota_request,
    attempt_id uuid REFERENCES quota_attempt,
    day date NOT NULL,
    kind text NOT NULL,
    owner uuid NOT NULL,
    reserved_delta bigint NOT NULL,
    used_delta bigint NOT NULL DEFAULT 0,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY(day,kind,owner) REFERENCES quota_bucket
);
CREATE FUNCTION quota_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'append only';
END $$;
CREATE TRIGGER immutable_entries BEFORE UPDATE OR DELETE OR TRUNCATE ON quota_entry
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();
CREATE TRIGGER immutable_prices BEFORE UPDATE OR DELETE OR TRUNCATE ON quota_policy
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();
