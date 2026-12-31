BEGIN;
SET LOCAL search_path = pg_catalog, public, pg_temp;
SET LOCAL lock_timeout = '2s';
LOCK TABLE public.model_draft, public.model_verified, public.quota_active, public.quota_policy,
    public.quota_request, public.quota_bucket, public.usage_archive, public.quota_pause,
    public.quota_limits, public.quota_attempt, public.quota_entry, public.repair_chain, public.admin_audit,
    public.flyway_schema_history, public.local_key_bootstrap IN ACCESS EXCLUSIVE MODE;
INSERT INTO public.local_key_bootstrap(singleton)
SELECT true WHERE current_database()='syntax_real' AND current_user='syntax_real' AND session_user=current_user
    AND NOT EXISTS (SELECT FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid() AND backend_type='client backend')
    AND EXISTS (SELECT FROM public.flyway_schema_history WHERE version='15' AND success)
    AND EXISTS (SELECT FROM public.flyway_schema_history WHERE version='16' AND success)
    AND EXISTS (SELECT FROM public.flyway_schema_history WHERE version='17' AND success)
    AND EXISTS (SELECT FROM public.flyway_schema_history WHERE version='18' AND success)
    AND NOT EXISTS (SELECT FROM public.flyway_schema_history WHERE NOT success OR version IS NULL OR version::numeric>18)
    AND NOT EXISTS (SELECT FROM public.model_draft)
    AND NOT EXISTS (SELECT FROM public.model_verified)
    AND NOT EXISTS (SELECT FROM public.quota_policy)
    AND NOT EXISTS (SELECT FROM public.quota_active)
    AND NOT EXISTS (SELECT FROM public.quota_request)
    AND NOT EXISTS (SELECT FROM public.quota_bucket)
    AND NOT EXISTS (SELECT FROM public.usage_archive)
    AND NOT EXISTS (SELECT FROM public.quota_pause)
    AND NOT EXISTS (SELECT FROM public.quota_limits)
    AND NOT EXISTS (SELECT FROM public.quota_attempt)
    AND NOT EXISTS (SELECT FROM public.quota_entry)
    AND NOT EXISTS (SELECT FROM public.repair_chain)
    AND NOT EXISTS (SELECT FROM public.admin_audit)
    AND NOT EXISTS (SELECT FROM public.local_key_bootstrap)
RETURNING 'EMPTY';
COMMIT;
