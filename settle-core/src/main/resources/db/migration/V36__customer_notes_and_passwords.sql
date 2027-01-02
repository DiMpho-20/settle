-- What customers write beside their own payments, and passwords that can be changed. See ADR-0032.

-- A note can be about a person, and the ledger and the payments can never be edited. So it is kept apart
-- and goes when the customer goes. The bank and the other customer never see it.
CREATE TABLE customer_payment_note (
    payment_id  uuid PRIMARY KEY REFERENCES payment (id),
    customer_id uuid NOT NULL REFERENCES customer (id) ON DELETE CASCADE,
    note        text NOT NULL CHECK (length(note) BETWEEN 1 AND 140)
);
CREATE INDEX customer_payment_note_customer_idx ON customer_payment_note (customer_id);

GRANT SELECT, INSERT ON customer_payment_note TO settle_app;

-- Of a customer, only the password can change.
GRANT UPDATE (password_hash) ON customer TO settle_app;
