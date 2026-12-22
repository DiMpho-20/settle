-- Transactional outbox: the intent to send a message, committed together with the state change
-- that requires it. See docs/design/outbox.md.

CREATE TABLE outbox_event (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    event_type      text        NOT NULL CHECK (event_type IN ('SEND_INSTRUCTION')),
    payment_id      uuid        NOT NULL REFERENCES payment (id),
    status          text        NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'DELIVERED', 'DEAD')),
    -- Counts claims. Also the fencing token: only the latest claim may record a result.
    attempts        integer     NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    attempt_limit   integer     NOT NULL CHECK (attempt_limit > 0),
    -- When a relay may claim it. A claim moves this forward, so an abandoned one comes due again.
    next_attempt_at timestamptz,
    last_error      text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    finished_at     timestamptz,
    UNIQUE (payment_id, event_type),
    CONSTRAINT outbox_event_pending_is_scheduled CHECK ((status = 'PENDING') = (next_attempt_at IS NOT NULL)),
    CONSTRAINT outbox_event_finished_has_time CHECK ((status = 'PENDING') = (finished_at IS NULL)),
    CONSTRAINT outbox_event_dead_has_reason CHECK (status <> 'DEAD' OR last_error IS NOT NULL)
);

CREATE INDEX outbox_event_due_idx  ON outbox_event (next_attempt_at) WHERE status = 'PENDING';
CREATE INDEX outbox_event_dead_idx ON outbox_event (finished_at)     WHERE status = 'DEAD';

-- Payments accepted before the outbox existed. Those with no sign of delivery and no outcome are
-- queued, including the ones a crash left without an instruction.
INSERT INTO outbox_event (event_type, payment_id, status, attempt_limit, next_attempt_at, finished_at, last_error)
SELECT 'SEND_INSTRUCTION', p.id, s.status, 10,
       CASE WHEN s.status = 'PENDING' THEN now() END,
       CASE WHEN s.status <> 'PENDING' THEN now() END,
       CASE WHEN s.status = 'DEAD' THEN 'never received by the bank (before the outbox)' END
  FROM payment p
  CROSS JOIN LATERAL (
       SELECT CASE
                  WHEN p.state IN ('ROUTED', 'CLEARED', 'SETTLED')
                    OR EXISTS (SELECT 1 FROM inbound_message m WHERE m.payment_id = p.id)
                    OR EXISTS (SELECT 1 FROM payment_instruction i JOIN payment_attempt a ON a.message_id = i.message_id
                                WHERE i.payment_id = p.id AND a.outcome = 'DELIVERED') THEN 'DELIVERED'
                  WHEN p.state = 'REVERSED' THEN 'DEAD'
                  ELSE 'PENDING'
              END AS status) s
 WHERE p.creditor_agent IS NOT NULL AND p.state NOT IN ('RECEIVED', 'REJECTED');

-- M1: an off-us payment cannot commit as accepted without the event that sends it.
CREATE FUNCTION require_outbox_event() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM outbox_event WHERE payment_id = NEW.id AND event_type = 'SEND_INSTRUCTION') THEN
        RAISE EXCEPTION 'payment % is accepted without an outbox event to send it', NEW.id
            USING ERRCODE = 'integrity_constraint_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER payment_accepted_has_outbox_event
    AFTER INSERT OR UPDATE OF state ON payment
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.state = 'ACCEPTED' AND NEW.creditor_agent IS NOT NULL)
    EXECUTE FUNCTION require_outbox_event();

-- What people did to payments and messages by hand, and why. Append only.
CREATE TABLE operator_action (
    id              bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    action          text        NOT NULL CHECK (action IN ('RETRY_DELIVERY', 'CLEAR', 'REVERSE', 'REVIEW_CONFLICT')),
    payment_id      uuid        NOT NULL REFERENCES payment (id),
    -- The conflicting report that was reviewed; at most one review per report.
    message_id      text        UNIQUE REFERENCES inbound_message (message_id),
    operator        text        NOT NULL CHECK (length(trim(operator)) BETWEEN 1 AND 100),
    reason          text        NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 500),
    performed_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT operator_action_review_names_message CHECK ((action = 'REVIEW_CONFLICT') = (message_id IS NOT NULL))
);

CREATE INDEX operator_action_payment_idx ON operator_action (payment_id, id);

CREATE TRIGGER operator_action_append_only BEFORE UPDATE OR DELETE ON operator_action
    FOR EACH ROW EXECUTE FUNCTION reject_ledger_mutation();

GRANT SELECT, INSERT, UPDATE ON outbox_event    TO settle_app;
GRANT SELECT, INSERT         ON operator_action TO settle_app;
