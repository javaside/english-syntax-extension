-- No FK: deleting an account must neither block erasure nor turn a trial into public access.
ALTER TABLE quota_active ADD COLUMN trial_account uuid,
    ADD COLUMN trial_github text,
    ADD COLUMN scope_epoch bigint NOT NULL DEFAULT 0,
    ADD CHECK ((trial_account IS NULL) = (trial_github IS NULL)),
    ADD CHECK (trial_github ~ '^[1-9][0-9]{0,19}$');
ALTER TABLE quota_request ADD COLUMN scope_epoch bigint NOT NULL DEFAULT 0;

-- Invalidate pending claims and stale forms even after pause/resume (ABA).
CREATE FUNCTION advance_scope() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.scope_epoch := OLD.scope_epoch + 1;
    RETURN NEW;
END $$;
CREATE TRIGGER advance_scope BEFORE UPDATE OF paused, trial_account, trial_github ON quota_active
    FOR EACH ROW EXECUTE FUNCTION advance_scope();

ALTER TABLE admin_audit DROP CONSTRAINT admin_audit_action_check,
    ADD CHECK(action IN ('ALL','PRELOAD','OPEN','DISABLE','REVOKE','POLICY','TRIAL'));
