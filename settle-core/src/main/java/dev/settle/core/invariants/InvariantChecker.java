package dev.settle.core.invariants;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Read-only SQL checks for the invariants in docs/architecture/invariants.md. Each query returns the rows that
 * violate its invariant, so an empty result means the invariant holds. Runs after every
 * integration test, at the end of every chaos run, and against a live database with
 * {@link InvariantCheckCommand}.
 *
 * <p>L3 (append only) concerns history rather than current state, so it is verified by tests that
 * attempt mutations instead of by a query here.
 */
@Component
public class InvariantChecker {

    record Check(String id, String description, String sql) {}

    static final List<Check> CHECKS = List.of(
            new Check("L1", "journal entry is unbalanced or has fewer than two postings", """
                    SELECT 'entry ' || je.id || ': ' || count(p.id) || ' posting(s), sum ' || coalesce(sum(p.amount), 0)
                      FROM journal_entry je
                      LEFT JOIN posting p ON p.journal_entry_id = je.id
                     GROUP BY je.id
                    HAVING count(p.id) < 2 OR coalesce(sum(p.amount), 0) <> 0
                    """),
            new Check("L2", "posting account currency differs from its entry currency", """
                    SELECT 'posting ' || p.id || ': account ' || a.id || ' in ' || a.currency
                           || ', entry ' || je.id || ' in ' || je.currency
                      FROM posting p
                      JOIN journal_entry je ON je.id = p.journal_entry_id
                      JOIN account a ON a.id = p.account_id
                     WHERE a.currency <> je.currency
                    """),
            new Check("L4", "account has no cached balance row", """
                    SELECT 'account ' || a.id
                      FROM account a
                      LEFT JOIN account_balance b ON b.account_id = a.id
                     WHERE b.account_id IS NULL
                    """),
            new Check("L4", "cached balance differs from the sum of postings", """
                    SELECT 'account ' || b.account_id || ': cached ' || b.balance || ', derived ' || coalesce(p.total, 0)
                      FROM account_balance b
                      LEFT JOIN (SELECT account_id, sum(amount) AS total FROM posting GROUP BY account_id) p
                             ON p.account_id = b.account_id
                     WHERE b.balance <> coalesce(p.total, 0)
                    """),
            new Check("L6", "balance derived from postings is below the account's floor", """
                    SELECT 'account ' || b.account_id || ': holder balance ' || coalesce(p.total, 0) * b.normal_sign
                           || ', floor ' || b.holder_floor
                      FROM account_balance b
                      LEFT JOIN (SELECT account_id, sum(amount) AS total FROM posting GROUP BY account_id) p
                             ON p.account_id = b.account_id
                     WHERE b.holder_floor IS NOT NULL
                       AND coalesce(p.total, 0) * b.normal_sign < b.holder_floor
                    """),
            new Check("L5", "balances do not sum to zero for a currency", """
                    SELECT a.currency || ': sum ' || sum(b.balance)
                      FROM account_balance b
                      JOIN account a ON a.id = b.account_id
                     GROUP BY a.currency
                    HAVING sum(b.balance) <> 0
                    """),
            new Check("P1", "payment has a repeated ledger effect", """
                    SELECT reference || ': ' || count(*) || ' ' || entry_type || ' entries'
                      FROM journal_entry
                     WHERE reference LIKE 'payment:%'
                     GROUP BY reference, entry_type
                    HAVING count(*) > 1
                    """),
            new Check("P1", "payment was both cleared and reversed", """
                    SELECT reference
                      FROM journal_entry
                     WHERE reference LIKE 'payment:%'
                     GROUP BY reference
                    HAVING bool_or(entry_type = 'PAYMENT_CLEARED') AND bool_or(entry_type = 'PAYMENT_REVERSED')
                    """),
            // The legal moves are written out again here so that a mistake in PaymentState is caught too.
            new Check("P3", "payment made an illegal transition", """
                    SELECT 'payment ' || payment_id || ': ' || coalesce(from_state, 'nothing') || ' -> ' || to_state
                      FROM payment_transition
                     WHERE coalesce(from_state, '') || '>' || to_state NOT IN (
                               '>RECEIVED',
                               'RECEIVED>REJECTED', 'RECEIVED>COMPLETED', 'RECEIVED>ACCEPTED',
                               'ACCEPTED>ROUTED', 'ACCEPTED>UNKNOWN',
                               'ROUTED>UNKNOWN', 'ROUTED>CLEARED', 'ROUTED>REVERSED',
                               'UNKNOWN>ROUTED', 'UNKNOWN>CLEARED', 'UNKNOWN>REVERSED',
                               'CLEARED>SETTLED')
                    """),
            new Check("P3", "payment transition log has a gap or does not end in the current state", """
                    WITH log AS (
                        SELECT payment_id, from_state, to_state,
                               lag(to_state) OVER w AS previous, lead(to_state) OVER w AS next
                          FROM payment_transition
                        WINDOW w AS (PARTITION BY payment_id ORDER BY id))
                    SELECT 'payment ' || payment_id || ': ' || coalesce(previous, 'nothing') || ' followed by a move from '
                           || coalesce(from_state, 'nothing')
                      FROM log
                     WHERE from_state IS DISTINCT FROM previous
                    UNION ALL
                    SELECT 'payment ' || p.id || ' is ' || p.state || ', log ends in ' || coalesce(log.to_state, 'nothing')
                      FROM payment p
                      LEFT JOIN log ON log.payment_id = p.id AND log.next IS NULL
                     WHERE log.to_state IS DISTINCT FROM p.state
                    """),
            // Reports recorded before V10 have no reported_status and are taken as evidence.
            new Check("P5", "payment has a final outcome without evidence from the beneficiary bank or an operator", """
                    SELECT 'payment ' || p.id || ' is ' || p.state
                      FROM payment p
                     WHERE p.state IN ('CLEARED', 'SETTLED', 'REVERSED')
                       AND NOT EXISTS (
                               SELECT 1 FROM inbound_message m
                                WHERE m.payment_id = p.id AND m.outcome = 'APPLIED'
                                  AND coalesce(m.reported_status, '') IN
                                      ('', CASE WHEN p.state = 'REVERSED' THEN 'RJCT' ELSE 'ACSC' END))
                       AND NOT (p.state = 'REVERSED' AND EXISTS (
                               SELECT 1 FROM payment_instruction i
                                 JOIN payment_attempt a ON a.message_id = i.message_id
                                WHERE i.payment_id = p.id AND a.kind = 'ENQUIRY' AND a.outcome = 'NOT_RECEIVED'
                                  AND a.attempted_at >= i.expires_at
                                  AND NOT EXISTS (SELECT 1 FROM payment_attempt d
                                                   WHERE d.message_id = i.message_id AND d.outcome = 'DELIVERED')
                                  AND NOT EXISTS (SELECT 1 FROM inbound_message m
                                                   WHERE m.payment_id = p.id AND m.outcome = 'APPLIED')))
                       AND NOT EXISTS (
                               SELECT 1 FROM operator_action o
                                WHERE o.payment_id = p.id
                                  AND o.action = CASE WHEN p.state = 'REVERSED' THEN 'REVERSE' ELSE 'CLEAR' END)
                    """),
            new Check("M1", "accepted off-us payment has no outbox event to send it", """
                    SELECT 'payment ' || p.id || ' is ' || p.state
                      FROM payment p
                     WHERE p.creditor_agent IS NOT NULL AND p.state NOT IN ('RECEIVED', 'REJECTED')
                       AND NOT EXISTS (SELECT 1 FROM outbox_event e
                                        WHERE e.payment_id = p.id AND e.event_type = 'SEND_INSTRUCTION')
                    """),
            new Check("M1", "instruction exists for a payment that was never accepted", """
                    SELECT 'instruction ' || i.message_id || ' for payment ' || p.id || ', ' || p.state
                      FROM payment_instruction i JOIN payment p ON p.id = i.payment_id
                     WHERE p.state IN ('RECEIVED', 'REJECTED', 'COMPLETED')
                    """),
            new Check("M2", "payment had more than one final report applied", """
                    SELECT 'payment ' || payment_id || ': ' || count(*)
                      FROM inbound_message
                     WHERE outcome = 'APPLIED' AND coalesce(reported_status, '') <> 'PDNG'
                     GROUP BY payment_id
                    HAVING count(*) > 1
                    """),
            // The entries each state implies (types sorted). SETTLED gains settlement entries in Phase 8.
            new Check("P4", "payment state does not match its ledger entries", """
                    WITH entries AS (
                        SELECT reference, string_agg(entry_type, ',' ORDER BY entry_type) AS types
                          FROM journal_entry
                         WHERE reference LIKE 'payment:%'
                         GROUP BY reference)
                    SELECT 'payment ' || p.id || ' is ' || p.state || ' with entries [' || coalesce(e.types, '') || ']'
                      FROM payment p
                      LEFT JOIN entries e ON e.reference = 'payment:' || p.id
                     WHERE coalesce(e.types, '') IS DISTINCT FROM CASE p.state
                               WHEN 'RECEIVED'  THEN ''
                               WHEN 'REJECTED'  THEN ''
                               WHEN 'COMPLETED' THEN 'ON_US_TRANSFER'
                               WHEN 'ACCEPTED'  THEN 'PAYMENT_ACCEPTED'
                               WHEN 'ROUTED'    THEN 'PAYMENT_ACCEPTED'
                               WHEN 'UNKNOWN'   THEN 'PAYMENT_ACCEPTED'
                               WHEN 'CLEARED'   THEN 'PAYMENT_ACCEPTED,PAYMENT_CLEARED'
                               WHEN 'SETTLED'   THEN 'PAYMENT_ACCEPTED,PAYMENT_CLEARED'
                               WHEN 'REVERSED'  THEN 'PAYMENT_ACCEPTED,PAYMENT_REVERSED'
                           END
                    """),
            new Check("P4", "payment entry moves a different amount from the payment", """
                    SELECT 'entry ' || je.id || ' (' || je.entry_type || ') for payment ' || p.id || ' moves '
                           || sum(po.amount) FILTER (WHERE po.amount > 0) || ', payment is ' || p.amount
                      FROM payment p
                      JOIN journal_entry je ON je.reference = 'payment:' || p.id
                      JOIN posting po ON po.journal_entry_id = je.id
                     GROUP BY je.id, je.entry_type, p.id, p.amount
                    HAVING sum(po.amount) FILTER (WHERE po.amount > 0) IS DISTINCT FROM p.amount
                    """),
            new Check("P4", "ledger entry references a payment that does not exist", """
                    SELECT 'entry ' || je.id || ' references ' || je.reference
                      FROM journal_entry je
                     WHERE je.reference LIKE 'payment:%'
                       AND NOT EXISTS (SELECT 1 FROM payment p WHERE 'payment:' || p.id = je.reference)
                    """));

    static final List<Check> LIVENESS_CHECKS = List.of(
            new Check("V1", "payment has been in flight for too long", """
                    SELECT 'payment ' || id || ' is ' || state || ' since ' || created_at
                      FROM payment
                     WHERE state IN ('RECEIVED', 'ACCEPTED', 'ROUTED', 'UNKNOWN')
                       AND created_at <= now() - :limit * interval '1 millisecond'
                    """),
            new Check("V2", "message has been neither delivered nor given up on for too long", """
                    SELECT 'event ' || id || ' for payment ' || payment_id || ', ' || attempts || ' attempt(s)'
                      FROM outbox_event
                     WHERE status = 'PENDING' AND created_at <= now() - :limit * interval '1 millisecond'
                    """));

    private final JdbcClient jdbc;

    public InvariantChecker(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The safety invariants, which hold at every commit. */
    public List<Violation> check() {
        return CHECKS.stream().flatMap(check -> run(check, Map.of()).stream()).toList();
    }

    /**
     * The liveness invariants: work that has been unfinished for longer than {@code limit}. A bank
     * that is down makes these fail without anything being wrong in Settle, so choose a limit that
     * leaves it time to come back.
     */
    public List<Violation> unfinishedFor(Duration limit) {
        return LIVENESS_CHECKS.stream().flatMap(check -> run(check, Map.of("limit", limit.toMillis())).stream()).toList();
    }

    List<Violation> run(Check check, Map<String, Object> params) {
        return jdbc.sql(check.sql()).params(params).query(String.class).list().stream()
                .map(detail -> new Violation(check.id(), check.description(), detail)).toList();
    }
}
