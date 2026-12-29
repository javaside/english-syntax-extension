-- No active pointer: an insert cannot change dispatch or scope.
CREATE TABLE model_draft (
    version integer PRIMARY KEY CHECK(version > 0),
    model text NOT NULL CHECK(model = 'deepseek-flash'),
    price_version bigint NOT NULL,
    master_id bytea NOT NULL CHECK(octet_length(master_id)=32),
    nonce bytea NOT NULL UNIQUE CHECK(octet_length(nonce)=12),
    ciphertext bytea NOT NULL,
    operator text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE TRIGGER immutable_model_drafts BEFORE UPDATE OR DELETE OR TRUNCATE ON model_draft
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();
