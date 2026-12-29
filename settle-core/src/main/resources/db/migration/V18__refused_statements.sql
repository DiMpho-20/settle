-- Statements that Settle could not use, so that an operator sees them (R-15). See
-- docs/design/settlement.md.
--
-- One row per bank and cycle, however often the bank is asked again: it says when the first and the
-- latest refusal were, and why the latest one was. It is solved once participant_statement has the
-- bank's statement for the cycle. That is not stored here, so the two cannot disagree.
CREATE TABLE refused_statement (
    cycle_id         bigint      NOT NULL REFERENCES settlement_cycle (id),
    participant_code text        NOT NULL REFERENCES participant (code),
    kind             text        NOT NULL CHECK (kind IN ('UNREADABLE', 'TOO_LARGE', 'INVALID')),
    reason           text        NOT NULL CHECK (length(reason) <= 500),
    -- Enough to recognise the answer. It is not used for anything else; the bank keeps the statement.
    answer_start     text        CHECK (length(answer_start) <= 1000),
    answer_length    integer     CHECK (answer_length >= 0),
    first_refused_at timestamptz NOT NULL DEFAULT now(),
    last_refused_at  timestamptz NOT NULL DEFAULT now(),
    times            integer     NOT NULL DEFAULT 1 CHECK (times > 0),
    PRIMARY KEY (cycle_id, participant_code),
    CONSTRAINT refused_statement_too_large_was_not_kept CHECK (
        (kind = 'TOO_LARGE') = (answer_start IS NULL) AND (answer_start IS NULL) = (answer_length IS NULL))
);

GRANT SELECT, INSERT, UPDATE ON refused_statement TO settle_app;
