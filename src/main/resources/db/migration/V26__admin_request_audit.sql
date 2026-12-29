CREATE TABLE admin_request_audit (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    actor text NOT NULL CHECK (actor <> ''),
    action text NOT NULL CHECK (action <> ''),
    target_id uuid,
    http_status smallint NOT NULL CHECK (http_status BETWEEN 100 AND 599)
);

CREATE INDEX admin_request_audit_history ON admin_request_audit (recorded_at DESC, id DESC);

CREATE FUNCTION reject_admin_audit_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Administrative request audit is append-only';
END;
$$;

CREATE TRIGGER admin_request_audit_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON admin_request_audit
    FOR EACH STATEMENT EXECUTE FUNCTION reject_admin_audit_change();
