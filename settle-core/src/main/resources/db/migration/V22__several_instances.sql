-- Who has signed in, shared by every instance. The tables are Spring Session's own (schema-postgresql.sql).
CREATE TABLE spring_session (
    primary_id            char(36) NOT NULL PRIMARY KEY,
    session_id            char(36) NOT NULL,
    creation_time         bigint   NOT NULL,
    last_access_time      bigint   NOT NULL,
    max_inactive_interval int      NOT NULL,
    expiry_time           bigint   NOT NULL,
    principal_name        varchar(100)
);
CREATE UNIQUE INDEX spring_session_ix1 ON spring_session (session_id);
CREATE INDEX spring_session_ix2 ON spring_session (expiry_time);
CREATE INDEX spring_session_ix3 ON spring_session (principal_name);

CREATE TABLE spring_session_attributes (
    session_primary_id char(36)     NOT NULL REFERENCES spring_session (primary_id) ON DELETE CASCADE,
    attribute_name     varchar(200) NOT NULL,
    attribute_bytes    bytea        NOT NULL,
    PRIMARY KEY (session_primary_id, attribute_name)
);
GRANT SELECT, INSERT, UPDATE, DELETE ON spring_session, spring_session_attributes TO settle_app;

-- An instruction is written only for a payment that waits to be sent. The row lock makes this and an
-- operator's refund of a payment that was never sent take turns, also when they run in different instances.
CREATE FUNCTION check_instruction_is_awaited() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    current_state text;
BEGIN
    SELECT state INTO current_state FROM payment WHERE id = NEW.payment_id FOR SHARE;
    IF current_state <> 'ACCEPTED' THEN
        RAISE EXCEPTION 'payment % is %, so no instruction may be written for it', NEW.payment_id, current_state
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER payment_instruction_awaited BEFORE INSERT ON payment_instruction
    FOR EACH ROW EXECUTE FUNCTION check_instruction_is_awaited();
