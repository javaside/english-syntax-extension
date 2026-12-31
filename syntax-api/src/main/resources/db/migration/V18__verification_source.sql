-- Route/audit FKs still point at the exact version and its frozen price.
-- Only the original verification owns the request; a reference is not a trial.
ALTER TABLE model_verified ADD COLUMN source_version integer REFERENCES model_verified(model_version),
    ADD CHECK (source_version IS NULL OR
        (source_version < model_version AND request_id IS NULL AND component_count IS NULL));

CREATE FUNCTION check_verification_source() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM model_verified v
        JOIN model_draft src ON src.version=v.model_version
        JOIN model_draft dst ON dst.profile_id=src.profile_id
        WHERE v.model_version=NEW.source_version AND v.source_version IS NULL
          AND v.verified_at=NEW.verified_at AND dst.version=NEW.model_version
          AND src.state='ENABLED' AND dst.state='ENABLED' AND src.model=dst.model
          AND src.master_id=dst.master_id
    ) THEN
        RAISE EXCEPTION 'Invalid model verification source' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER verification_source BEFORE INSERT ON model_verified
    FOR EACH ROW WHEN (NEW.source_version IS NOT NULL) EXECUTE FUNCTION check_verification_source();
