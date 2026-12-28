-- How a key's fingerprint was calculated. See docs/design/payments-api.md.
--   1: the fields joined with '|'. Text that contains '|' could make two requests look equal.
--   2: every field preceded by its length.
-- A stored fingerprint cannot be recalculated, so existing keys stay version 1 and are compared with
-- that calculation. The default is 1 because an older Settle that is still running does not name it.
ALTER TABLE idempotency_key
    ADD COLUMN fingerprint_version smallint NOT NULL DEFAULT 1 CHECK (fingerprint_version IN (1, 2));
