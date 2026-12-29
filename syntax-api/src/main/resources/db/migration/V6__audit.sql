CREATE TABLE admin_audit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    operator text NOT NULL,
    action text NOT NULL CHECK(action IN ('ALL','PRELOAD','OPEN','DISABLE','REVOKE','POLICY')),
    target uuid,
    previous_version bigint,
    version bigint,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX audit_age ON admin_audit(created_at);
CREATE TABLE security_event (
    event text NOT NULL CHECK(event IN ('LOGIN','DENIED','LOGOUT','WARN','PRELOAD','ALL')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX security_age ON security_event(created_at);
CREATE TABLE deletion_marker(account_id uuid PRIMARY KEY, deleted_at timestamptz NOT NULL);

-- Never multiply bigint limits in Java. Reservations count towards pressure.
CREATE FUNCTION budget_level(committed numeric, cap bigint) RETURNS text
LANGUAGE sql IMMUTABLE AS $$
    SELECT CASE WHEN cap IS NULL OR committed >= cap THEN 'ALL'
                WHEN committed*10 >= cap::numeric*9 THEN 'PRELOAD'
                WHEN committed*10 >= cap::numeric*8 THEN 'WARN' ELSE 'OPEN' END
$$;
CREATE FUNCTION budget_alert() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE cap bigint; stage text;
BEGIN
    SELECT site_limit INTO cap FROM quota_policy JOIN quota_active USING(version);
    stage := budget_level(NEW.used::numeric+NEW.reserved,cap);
    IF stage <> 'OPEN' AND stage <> budget_level(OLD.used::numeric+OLD.reserved,cap)
       AND NEW.used::numeric+NEW.reserved > OLD.used::numeric+OLD.reserved THEN
        INSERT INTO security_event(event) VALUES(stage);
        PERFORM pg_notify('budget_alert',stage);
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER budget_alert AFTER UPDATE ON quota_bucket FOR EACH ROW
    WHEN (NEW.kind='SITE') EXECUTE FUNCTION budget_alert();

ALTER TABLE quota_request ADD COLUMN settled_at timestamptz;
UPDATE quota_request SET settled_at=now() WHERE status IN ('USED','CANCELLED','RELEASED');
CREATE INDEX quota_settled ON quota_request(settled_at);
CREATE TABLE usage_archive (
    day date NOT NULL, kind text NOT NULL,
    reserved_delta bigint NOT NULL, used_delta bigint NOT NULL, recorded_at timestamptz NOT NULL
);
CREATE INDEX archive_age ON usage_archive(recorded_at);
-- Only an expired parent can retire its journal. Direct deletes, updates and truncate stay forbidden.
ALTER TABLE quota_entry DROP CONSTRAINT quota_entry_request_id_fkey,
    ADD FOREIGN KEY(request_id) REFERENCES quota_request ON DELETE CASCADE,
    ALTER CONSTRAINT quota_entry_attempt_id_fkey DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE quota_attempt DROP CONSTRAINT quota_attempt_request_id_fkey,
    ADD FOREIGN KEY(request_id) REFERENCES quota_request ON DELETE CASCADE;
CREATE INDEX entry_request ON quota_entry(request_id);
CREATE INDEX entry_attempt ON quota_entry(attempt_id);
CREATE INDEX entry_bucket ON quota_entry(day,kind,owner);
DROP TRIGGER immutable_entries ON quota_entry;
CREATE TRIGGER immutable_entries BEFORE UPDATE OR TRUNCATE ON quota_entry
    FOR EACH STATEMENT EXECUTE FUNCTION quota_immutable();
CREATE FUNCTION archive_entry() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF pg_trigger_depth() < 2 OR EXISTS(SELECT FROM quota_request WHERE id=OLD.request_id) THEN
        RAISE EXCEPTION 'append only';
    END IF;
    INSERT INTO usage_archive VALUES(OLD.day,OLD.kind,OLD.reserved_delta,OLD.used_delta,OLD.recorded_at);
    RETURN OLD;
END $$;
CREATE TRIGGER archive_entry BEFORE DELETE ON quota_entry FOR EACH ROW EXECUTE FUNCTION archive_entry();
CREATE FUNCTION protect_request() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.settled_at IS NULL OR OLD.status NOT IN ('USED','CANCELLED','RELEASED')
       OR OLD.settled_at > current_setting('syntax.retention_cutoff')::timestamptz
       OR EXISTS(SELECT FROM quota_attempt WHERE request_id=OLD.id AND reconciled_at IS NULL) THEN
        RAISE EXCEPTION 'unresolved or retained request';
    END IF;
    RETURN OLD;
END $$;
CREATE TRIGGER protect_request BEFORE DELETE ON quota_request FOR EACH ROW EXECUTE FUNCTION protect_request();
