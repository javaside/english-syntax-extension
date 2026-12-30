-- profile 1 is the pre-upgrade lineage. NULL settings identifies the original AAD format.
ALTER TABLE model_draft DROP CONSTRAINT model_draft_model_check,
    ADD COLUMN profile_id integer NOT NULL DEFAULT 1 CHECK(profile_id>0),
    ADD COLUMN settings text,
    ADD COLUMN state text NOT NULL DEFAULT 'ENABLED' CHECK(state IN ('ENABLED','DISABLED','DELETED')),
    ADD CHECK ((settings IS NULL AND profile_id=1 AND model='deepseek-flash' AND state='ENABLED')
        OR (settings IS NOT NULL AND price_version=4000000000::bigint+version));
CREATE INDEX model_profile_history ON model_draft(profile_id,version DESC);
CREATE VIEW model_latest AS SELECT DISTINCT ON(profile_id) * FROM model_draft ORDER BY profile_id,version DESC;
