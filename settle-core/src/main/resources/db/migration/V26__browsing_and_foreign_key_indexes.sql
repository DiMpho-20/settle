-- Indexes for lists of payments and account statements, and for the foreign keys that had none.
-- Each list asks for the newest first and goes on from the last row it has seen.

-- All payments, and those in one state.
CREATE INDEX payment_created_idx ON payment (created_at DESC, id DESC);
CREATE INDEX payment_state_idx   ON payment (state, created_at DESC, id DESC);

-- Payments of one account. The one for payers replaces an index that could not go on within one moment.
CREATE INDEX payment_payer_created_idx ON payment (payer_account_id, created_at DESC, id DESC);
DROP INDEX payment_payer_idx;
CREATE INDEX payment_payee_idx ON payment (payee_account_id, created_at DESC, id DESC) WHERE payee_account_id IS NOT NULL;

-- Payments to one bank.
CREATE INDEX payment_creditor_agent_idx ON payment (creditor_agent, created_at DESC, id DESC) WHERE creditor_agent IS NOT NULL;

-- References and names are looked up by how they begin, whatever their case.
CREATE INDEX payment_reference_idx ON payment (lower(reference) text_pattern_ops) WHERE reference IS NOT NULL;
CREATE INDEX account_name_idx      ON account (lower(name) text_pattern_ops);

-- A statement adds up every later posting of the account. With the amount in the index it does not need the table.
CREATE INDEX posting_account_amount_idx ON posting (account_id, id) INCLUDE (amount);
DROP INDEX posting_account_idx;

-- The other foreign keys.
CREATE INDEX payment_instruction_participant_idx      ON payment_instruction (participant_code);
CREATE INDEX reversal_original_entry_idx              ON reversal (original_entry_id);
CREATE INDEX reconciliation_resolution_matched_idx    ON reconciliation_resolution (matched_item_id) WHERE matched_item_id IS NOT NULL;
CREATE INDEX refused_statement_participant_idx        ON refused_statement (participant_code);
CREATE INDEX incoming_payment_account_idx             ON incoming_payment (account_id) WHERE account_id IS NOT NULL;
