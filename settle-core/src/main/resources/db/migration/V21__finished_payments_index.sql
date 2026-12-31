-- The operator desk shows the payments that finished last. Without this, PostgreSQL sorts every finished
-- payment for it. Payments in flight have payment_next_check_idx.
CREATE INDEX payment_finished_idx ON payment (updated_at DESC, id) WHERE next_check_at IS NULL;
