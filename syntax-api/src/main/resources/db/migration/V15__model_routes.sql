ALTER TABLE quota_active
    ADD COLUMN core_model integer REFERENCES model_verified,
    ADD COLUMN detail_model integer REFERENCES model_verified,
    ADD COLUMN chat_model integer REFERENCES model_verified,
    ADD COLUMN correction_model integer REFERENCES model_verified;
DROP TRIGGER advance_scope ON quota_active;
CREATE TRIGGER advance_scope BEFORE UPDATE OF paused,trial_account,trial_github,model_version,
    core_model,detail_model,chat_model,correction_model ON quota_active
    FOR EACH ROW EXECUTE FUNCTION advance_scope();
ALTER TABLE admin_audit DROP CONSTRAINT admin_audit_action_check,
    ADD CHECK(action IN ('ALL','PRELOAD','OPEN','DISABLE','REVOKE','POLICY','TRIAL','EMERGENCY','RESET','ROUTE')),
    ADD COLUMN routes jsonb;
-- Existing requests keep their original policy pricing; never infer a version from today's pointer.
ALTER TABLE quota_request ADD COLUMN model_version integer, ADD COLUMN price_version bigint,
    ADD FOREIGN KEY(model_version,price_version) REFERENCES model_draft(version,price_version) MATCH FULL,
    ADD CHECK(trial_model IS NULL OR model_version IS NULL OR trial_model=model_version);
CREATE TRIGGER immutable_request_snapshot BEFORE UPDATE OF model_version,price_version,policy_version,scope_epoch,trial_model ON quota_request
    FOR EACH ROW EXECUTE FUNCTION quota_immutable();
ALTER TABLE quota_attempt ADD COLUMN cached_tokens bigint CHECK(cached_tokens BETWEEN 0 AND input_tokens);
CREATE VIEW routed_models AS SELECT DISTINCT d.version,d.profile_id,
    coalesce(d.settings::jsonb->>'provider','deepseek') AS provider,
    coalesce(d.settings::jsonb->>'baseUrl','https://api.deepseek.com') AS destination
    FROM quota_active a JOIN model_draft d ON d.version IN
    (a.model_version,a.core_model,a.detail_model,a.chat_model,a.correction_model);
-- Existing grants cover only the original DeepSeek endpoint. Bind exact provider + URL, not mutable profile IDs.
ALTER TABLE devices ADD COLUMN supplier_scope text NOT NULL DEFAULT '[["deepseek", "https://api.deepseek.com"]]';
CREATE VIEW supplier_scope AS SELECT coalesce(jsonb_agg(pair ORDER BY pair)::text,
    '[["deepseek", "https://api.deepseek.com"]]') AS value
    FROM (SELECT DISTINCT jsonb_build_array(provider,destination) AS pair FROM routed_models) suppliers;
