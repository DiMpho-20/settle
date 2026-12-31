-- M2 with more than one bank: a message id is unique to the bank that chose it. An id that a bank uses
-- again for other content is kept as a conflict of its own instead of being taken for a repetition
-- (R-16). See docs/design/failure-handling.md.

ALTER TABLE operator_action DROP CONSTRAINT operator_action_message_id_fkey, DROP CONSTRAINT operator_action_message_id_key;
ALTER TABLE inbound_message
    DROP CONSTRAINT inbound_message_pkey,
    ADD COLUMN id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    -- OUTCOME: the report contradicts the payment's final outcome. REUSED_ID: an earlier message of the
    -- bank has the same id and says something else. TWO_PAYMENTS: its two references disagree.
    ADD COLUMN conflict_kind text CHECK (conflict_kind IN ('OUTCOME', 'REUSED_ID', 'TWO_PAYMENTS'));

-- The rows are the ones that were there. Only the new columns are filled in, so the triggers that keep
-- both tables append only are off for these two statements.
ALTER TABLE inbound_message DISABLE TRIGGER inbound_message_append_only;
UPDATE inbound_message SET conflict_kind = 'OUTCOME' WHERE outcome = 'CONFLICT';
ALTER TABLE inbound_message ENABLE TRIGGER inbound_message_append_only;

ALTER TABLE operator_action ADD COLUMN inbound_message_id bigint UNIQUE REFERENCES inbound_message (id);
ALTER TABLE operator_action DISABLE TRIGGER operator_action_append_only;
UPDATE operator_action o SET inbound_message_id = m.id FROM inbound_message m WHERE m.message_id = o.message_id;
ALTER TABLE operator_action ENABLE TRIGGER operator_action_append_only;
ALTER TABLE operator_action ADD CONSTRAINT operator_action_names_the_reviewed_message
    CHECK ((message_id IS NULL) = (inbound_message_id IS NULL));

-- A reused id whose payment is not known is UNMATCHED, like any report about an unknown payment.
ALTER TABLE inbound_message ADD CONSTRAINT inbound_message_conflict_has_kind CHECK (
    (outcome = 'CONFLICT' AND conflict_kind IS NOT NULL AND payment_id IS NOT NULL)
    OR (outcome = 'UNMATCHED' AND coalesce(conflict_kind, 'REUSED_ID') = 'REUSED_ID')
    OR (outcome IN ('APPLIED', 'IGNORED') AND conflict_kind IS NULL));

-- One message for each id of a bank, and each other content under that id once, however often it is sent.
CREATE UNIQUE INDEX inbound_message_one_per_bank_and_id
    ON inbound_message (participant_code, message_id) WHERE conflict_kind IS DISTINCT FROM 'REUSED_ID';
CREATE UNIQUE INDEX inbound_message_reused_id_once
    ON inbound_message (participant_code, message_id, md5(payload)) WHERE conflict_kind = 'REUSED_ID';
