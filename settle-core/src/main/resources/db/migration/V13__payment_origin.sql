-- Where a payment came from, so that work done for it later (a retry, an enquiry, a report after
-- a restart) is logged and traced together with the request that made it. See docs/design/observability.md.

ALTER TABLE payment
    -- Chosen by the client or by Settle. Null for payments made before this migration.
    ADD COLUMN correlation_id text CHECK (length(correlation_id) BETWEEN 1 AND 64),
    -- W3C trace context of the submission. Null when it was not traced.
    ADD COLUMN traceparent    text CHECK (length(traceparent) <= 64);
