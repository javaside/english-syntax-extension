-- A policy switch changes the denominator without touching the SITE bucket.
CREATE FUNCTION policy_budget_alert() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    old_cap bigint;
    new_cap bigint;
    committed numeric;
    stage text;
BEGIN
    SELECT site_limit INTO STRICT old_cap FROM quota_policy WHERE version=OLD.version;
    SELECT site_limit INTO STRICT new_cap FROM quota_policy WHERE version=NEW.version;
    IF new_cap >= old_cap THEN RETURN NEW; END IF;

    SELECT used::numeric + reserved INTO committed FROM quota_bucket
    WHERE day=(clock_timestamp() AT TIME ZONE 'UTC')::date AND kind='SITE'
      AND owner='00000000-0000-0000-0000-000000000000';
    IF NOT FOUND THEN RETURN NEW; END IF;

    stage := budget_level(committed,new_cap);
    IF stage <> budget_level(committed,old_cap) THEN
        INSERT INTO security_event(event) VALUES(stage);
        PERFORM pg_notify('budget_alert',stage);
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER policy_budget_alert AFTER UPDATE OF version ON quota_active FOR EACH ROW
    WHEN (OLD.version <> NEW.version) EXECUTE FUNCTION policy_budget_alert();
