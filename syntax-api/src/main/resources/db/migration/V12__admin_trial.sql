ALTER TABLE quota_active ADD COLUMN emergency boolean NOT NULL DEFAULT false,
    ADD CHECK (NOT emergency OR paused);
ALTER TABLE quota_request ALTER COLUMN device_id DROP NOT NULL,
    ADD COLUMN trial_model integer REFERENCES model_draft,
    ADD CHECK ((device_id IS NOT NULL AND trial_model IS NULL AND client IS DISTINCT FROM 'ADMIN') OR
        (device_id IS NULL AND trial_model IS NOT NULL AND client IS NOT DISTINCT FROM 'ADMIN' AND task='CORE'));
CREATE UNIQUE INDEX one_trial ON quota_request ((true)) WHERE trial_model IS NOT NULL
    AND status IN ('RESERVED','DISPATCHED','FALLBACK');
ALTER TABLE model_verified ADD COLUMN request_id uuid UNIQUE, ADD COLUMN component_count integer CHECK(component_count>0);
-- Request records have independent retention; do not keep text or raw responses.
ALTER TABLE admin_audit DROP CONSTRAINT admin_audit_action_check,
    ADD CHECK(action IN ('ALL','PRELOAD','OPEN','DISABLE','REVOKE','POLICY','TRIAL','EMERGENCY','RESET'));
