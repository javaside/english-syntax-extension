-- Burn the upgrade authorization before creating files, even on an interrupted run.
CREATE TABLE local_key_bootstrap (singleton boolean PRIMARY KEY CHECK(singleton));
CREATE TRIGGER immutable_bootstrap BEFORE UPDATE OR DELETE OR TRUNCATE ON local_key_bootstrap
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();

CREATE TABLE quota_limits (
    version bigint PRIMARY KEY REFERENCES quota_policy,
    windows text NOT NULL CHECK (windows ~ '^[1-9][0-9]{0,8}(,[1-9][0-9]{0,8}){5}$')
);
CREATE TRIGGER immutable_limits BEFORE UPDATE OR DELETE OR TRUNCATE ON quota_limits
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();

-- Only W04 may append a successful, settled and validated trial. No upgrade backfill.
ALTER TABLE model_draft ADD UNIQUE(version,price_version);
CREATE TABLE model_verified (
    model_version integer PRIMARY KEY,
    price_version bigint NOT NULL,
    verified_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY(model_version,price_version) REFERENCES model_draft(version,price_version)
);
CREATE TRIGGER immutable_verification BEFORE UPDATE OR DELETE OR TRUNCATE ON model_verified
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();
ALTER TABLE quota_active ADD COLUMN model_version integer REFERENCES model_verified;
ALTER TABLE admin_audit ADD COLUMN model_version integer REFERENCES model_verified;
