-- Idempotency keys for mutating API requests (invariant P2). See docs/design/payments-api.md.
--
-- The key row is inserted first, the work is done, and the response is stored on the row, all in
-- one transaction. A concurrent request with the same key blocks on the uncommitted row until the
-- first commits, then reads the stored response. Because everything commits together, no other
-- transaction can ever see a key without its response.

CREATE TABLE idempotency_key (
    scope           text        NOT NULL,
    idempotency_key text        NOT NULL CHECK (length(idempotency_key) BETWEEN 1 AND 255),
    fingerprint     char(64)    NOT NULL,
    response_status integer     CHECK (response_status BETWEEN 100 AND 599),
    response_body   text,
    resource_id     text,
    created_at      timestamptz NOT NULL DEFAULT now(),
    completed_at    timestamptz,
    PRIMARY KEY (scope, idempotency_key),
    CONSTRAINT idempotency_key_response_complete
        CHECK ((response_status IS NULL) = (response_body IS NULL) AND (response_status IS NULL) = (completed_at IS NULL))
);

GRANT SELECT, INSERT, UPDATE ON idempotency_key TO settle_app;
