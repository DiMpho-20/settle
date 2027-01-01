package dev.settle.core.invariants;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

    /** Which part of the database a check can be narrowed to when only one payment is of interest. */
    private enum Scope {
        /** It compares totals or other things than payments, so only all of it makes sense. */
        EVERYTHING,
        PAYMENT,
        /** The customers on both sides of the payment, with everything that ever moved on their accounts. */
        CUSTOMERS
    }

    record Check(String id, String description, String sql, Scope scope) {

        Check(String id, String description, String sql) {
            this(id, description, sql, Scope.EVERYTHING);
        }

        private Check forPayment() {
            return new Check(id, description, sql, Scope.PAYMENT);
        }

        private Check forCustomers() {
            return new Check(id, description, sql, Scope.CUSTOMERS);
        }

        /**
         * The same query, in which each table holds only the rows of one payment. So there is one definition
         * of each invariant, and what the narrow check finds is what the full one would say about the payment.
         */
        private String narrowed() {
            String tables = scope == Scope.PAYMENT ? ONE_PAYMENT : ITS_CUSTOMERS;
            return "WITH " + tables + (sql.startsWith("WITH ") ? ", " + sql.substring(5) : " " + sql);
        }
    }

    private static final String ONE_PAYMENT = """
            payment AS (SELECT * FROM payment WHERE id = :payment),
            payment_transition AS (SELECT * FROM payment_transition WHERE payment_id = :payment),
            payment_instruction AS (SELECT * FROM payment_instruction WHERE payment_id = :payment),
            outbox_event AS (SELECT * FROM outbox_event WHERE payment_id = :payment),
            inbound_message AS (SELECT * FROM inbound_message WHERE payment_id = :payment),
            operator_action AS (SELECT * FROM operator_action WHERE payment_id = :payment),
            journal_entry AS (SELECT * FROM journal_entry WHERE reference = 'payment:' || CAST(:payment AS text)),
            posting AS (SELECT * FROM posting WHERE journal_entry_id IN (SELECT id FROM journal_entry))""";

    private static final String ITS_CUSTOMERS = """
            customer AS (SELECT unnest(ARRAY[payer_account_id, payee_account_id]) AS id FROM payment WHERE id = :payment),
            account AS (SELECT * FROM account WHERE id IN (SELECT id FROM customer)),
            account_balance AS (SELECT * FROM account_balance WHERE account_id IN (SELECT id FROM customer)),
            posting AS (SELECT * FROM posting WHERE account_id IN (SELECT id FROM customer))""";

    static final List<Check> CHECKS = List.of(
            new Check("L1", "journal entry is unbalanced or has fewer than two postings", """
                    SELECT 'entry ' || je.id || ': ' || count(p.id) || ' posting(s), sum ' || coalesce(sum(p.amount), 0)
                      FROM journal_entry je
                      LEFT JOIN posting p ON p.journal_entry_id = je.id
                     GROUP BY je.id
                    HAVING count(p.id) < 2 OR coalesce(sum(p.amount), 0) <> 0
                    """).forPayment(),
            new Check("L2", "posting account currency differs from its entry currency", """
                    SELECT 'posting ' || p.id || ': account ' || a.id || ' in ' || a.currency
                           || ', entry ' || je.id || ' in ' || je.currency
                      FROM posting p
                      JOIN journal_entry je ON je.id = p.journal_entry_id
                      JOIN account a ON a.id = p.account_id
                     WHERE a.currency <> je.currency
                    """).forPayment(),
            new Check("L4", "account has no cached balance row", """
                    SELECT 'account ' || a.id
                      FROM account a
                      LEFT JOIN account_balance b ON b.account_id = a.id
                     WHERE b.account_id IS NULL
                    """).forCustomers(),
            new Check("L4", "cached balance differs from the sum of postings", """
                    SELECT 'account ' || b.account_id || ': cached ' || b.balance || ', derived ' || coalesce(p.total, 0)
                      FROM account_balance b
                      LEFT JOIN (SELECT account_id, sum(amount) AS total FROM posting GROUP BY account_id) p
                             ON p.account_id = b.account_id
                     WHERE b.balance <> coalesce(p.total, 0)
                    """).forCustomers(),
            new Check("L6", "balance derived from postings is below the account's floor", """
                    SELECT 'account ' || b.account_id || ': holder balance ' || coalesce(p.total, 0) * b.normal_sign
                           || ', floor ' || b.holder_floor
                      FROM account_balance b
                      LEFT JOIN (SELECT account_id, sum(amount) AS total FROM posting GROUP BY account_id) p
                             ON p.account_id = b.account_id
                     WHERE b.holder_floor IS NOT NULL
                       AND coalesce(p.total, 0) * b.normal_sign < b.holder_floor
                    """).forCustomers(),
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
                    """).forPayment(),
            new Check("P1", "payment was both cleared and reversed", """
                    SELECT reference
                      FROM journal_entry
                     WHERE reference LIKE 'payment:%'
                     GROUP BY reference
                    HAVING bool_or(entry_type = 'PAYMENT_CLEARED') AND bool_or(entry_type = 'PAYMENT_REVERSED')
                    """).forPayment(),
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
                    """).forPayment(),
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
                    """).forPayment(),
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
                    """).forPayment(),
            new Check("M1", "accepted off-us payment has no outbox event to send it", """
                    SELECT 'payment ' || p.id || ' is ' || p.state
                      FROM payment p
                     WHERE p.creditor_agent IS NOT NULL AND p.state NOT IN ('RECEIVED', 'REJECTED')
                       AND NOT EXISTS (SELECT 1 FROM outbox_event e
                                        WHERE e.payment_id = p.id AND e.event_type = 'SEND_INSTRUCTION')
                    """).forPayment(),
            new Check("M1", "instruction exists for a payment that was never accepted", """
                    SELECT 'instruction ' || i.message_id || ' for payment ' || p.id || ', ' || p.state
                      FROM payment_instruction i JOIN payment p ON p.id = i.payment_id
                     WHERE p.state IN ('RECEIVED', 'REJECTED', 'COMPLETED')
                    """).forPayment(),
            new Check("M2", "payment had more than one final report applied", """
                    SELECT 'payment ' || payment_id || ': ' || count(*)
                      FROM inbound_message
                     WHERE outcome = 'APPLIED' AND coalesce(reported_status, '') <> 'PDNG'
                     GROUP BY payment_id
                    HAVING count(*) > 1
                    """).forPayment(),
            // The entries each state implies (types sorted). What pays a SETTLED payment is its cycle's entry (S2, S3).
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
                    """).forPayment(),
            new Check("P4", "payment entry moves a different amount from the payment", """
                    SELECT 'entry ' || je.id || ' (' || je.entry_type || ') for payment ' || p.id || ' moves '
                           || sum(po.amount) FILTER (WHERE po.amount > 0) || ', payment is ' || p.amount
                      FROM payment p
                      JOIN journal_entry je ON je.reference = 'payment:' || p.id
                      JOIN posting po ON po.journal_entry_id = je.id
                     GROUP BY je.id, je.entry_type, p.id, p.amount
                    HAVING sum(po.amount) FILTER (WHERE po.amount > 0) IS DISTINCT FROM p.amount
                    """).forPayment(),
            // Which account each entry takes from and pays, written out again like the legal moves above.
            new Check("P4", "payment entry debits or credits the wrong account", """
                    WITH expected AS (
                        SELECT je.id, je.entry_type, p.id AS payment,
                               CASE je.entry_type
                                   WHEN 'ON_US_TRANSFER'   THEN payer.code
                                   WHEN 'PAYMENT_ACCEPTED' THEN payer.code
                                   WHEN 'PAYMENT_CLEARED'  THEN 'IN-TRANSIT-' || p.currency
                                   WHEN 'PAYMENT_REVERSED' THEN 'IN-TRANSIT-' || p.currency
                               END AS debit,
                               CASE je.entry_type
                                   WHEN 'ON_US_TRANSFER'   THEN payee.code
                                   WHEN 'PAYMENT_ACCEPTED' THEN 'IN-TRANSIT-' || p.currency
                                   WHEN 'PAYMENT_CLEARED'  THEN 'DUE-TO-' || p.creditor_agent || '-' || p.currency
                                   WHEN 'PAYMENT_REVERSED' THEN payer.code
                               END AS credit
                          FROM payment p
                          JOIN journal_entry je ON je.reference = 'payment:' || p.id
                          JOIN account payer ON payer.id = p.payer_account_id
                          LEFT JOIN account payee ON payee.id = p.payee_account_id),
                    actual AS (
                        SELECT e.id, string_agg(a.code, ', ' ORDER BY a.code) FILTER (WHERE po.amount > 0) AS debit,
                               string_agg(a.code, ', ' ORDER BY a.code) FILTER (WHERE po.amount < 0) AS credit
                          FROM expected e
                          JOIN posting po ON po.journal_entry_id = e.id
                          JOIN account a ON a.id = po.account_id
                         GROUP BY e.id)
                    SELECT 'entry ' || e.id || ' (' || e.entry_type || ') for payment ' || e.payment || ' moves money from '
                           || coalesce(a.debit, 'nothing') || ' to ' || coalesce(a.credit, 'nothing') || ', expected '
                           || coalesce(e.debit, 'nothing') || ' to ' || coalesce(e.credit, 'nothing')
                      FROM expected e
                      LEFT JOIN actual a ON a.id = e.id
                     WHERE a.debit IS DISTINCT FROM e.debit OR a.credit IS DISTINCT FROM e.credit
                    """).forPayment(),
            // Acceptance and outcome each commit together with their entry, so this holds at every moment.
            new Check("P4", "money in transit is not what the payments in flight add up to", """
                    SELECT a.code || ': ledger ' || -b.balance || ', payments ' || coalesce(o.total, 0)
                      FROM account a
                      JOIN account_balance b ON b.account_id = a.id
                      LEFT JOIN (SELECT 'IN-TRANSIT-' || currency AS code, sum(amount) AS total
                                   FROM payment WHERE state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN') GROUP BY 1) o ON o.code = a.code
                     WHERE a.code LIKE 'IN-TRANSIT-%' AND -b.balance <> coalesce(o.total, 0)
                    """),
            new Check("P4", "ledger entry references a payment that does not exist", """
                    SELECT 'entry ' || je.id || ' references ' || je.reference
                      FROM journal_entry je
                     WHERE je.reference LIKE 'payment:%'
                       AND NOT EXISTS (SELECT 1 FROM payment p WHERE 'payment:' || p.id = je.reference)
                    """),
            new Check("S1", "net positions of a settlement cycle do not sum to zero", """
                    SELECT 'cycle ' || cycle_id || ': sum ' || sum(net_amount)
                      FROM settlement_position GROUP BY cycle_id HAVING sum(net_amount) <> 0
                    """),
            // The home institution's own position is the other side of the banks', which the check above covers.
            new Check("S1", "net position of a bank is not what its payments in the cycle add up to", """
                    SELECT 'cycle ' || cycle_id || ', bank ' || bank || ': position ' || coalesce(q.net_amount, 0)
                           || ', payments ' || coalesce(o.total, 0)
                      FROM (SELECT s.cycle_id, s.bank_code AS bank, s.net_amount, s.incoming_amount, s.payment_count, s.incoming_count
                              FROM settlement_position s WHERE EXISTS (SELECT 1 FROM participant p WHERE p.code = s.bank_code)) q
                      FULL JOIN (SELECT cycle_id, bank, sum(sent - received) AS total, sum(received) AS received,
                                        count(*) FILTER (WHERE sent > 0) AS sent_count, count(*) FILTER (WHERE received > 0) AS received_count
                                   FROM (SELECT settlement_cycle_id AS cycle_id, creditor_agent AS bank, amount AS sent, 0 AS received
                                           FROM payment WHERE state = 'SETTLED'
                                         UNION ALL
                                         SELECT settlement_cycle_id, participant_code, 0, amount
                                           FROM incoming_payment WHERE state = 'SETTLED') moved
                                  GROUP BY cycle_id, bank) o USING (cycle_id, bank)
                     WHERE (q.net_amount, q.incoming_amount, q.payment_count, q.incoming_count)
                           IS DISTINCT FROM (o.total, o.received, o.sent_count, o.received_count)
                    """),
            new Check("S2", "settlement cycle has more than one settlement entry", """
                    SELECT reference || ': ' || count(*) FROM journal_entry
                     WHERE entry_type = 'SETTLEMENT' GROUP BY reference HAVING count(*) > 1
                    """),
            new Check("S2", "settlement entry does not belong to a settled cycle", """
                    SELECT 'entry ' || je.id || ' references ' || coalesce(je.reference, 'nothing')
                      FROM journal_entry je
                     WHERE je.entry_type = 'SETTLEMENT'
                       AND NOT EXISTS (SELECT 1 FROM settlement_cycle c
                                        WHERE c.journal_entry_id = je.id AND je.reference = 'settlement:' || c.id)
                    """),
            new Check("S2", "settlement entry uses the wrong account", """
                    SELECT 'entry ' || je.id || ' ' || CASE WHEN po.amount > 0 THEN 'debits ' ELSE 'credits ' END || a.code
                           || ', expected ' || CASE WHEN po.amount > 0 THEN 'an amount due to a bank' ELSE 'an amount due from a bank' END
                           || ' or SETTLEMENT-' || je.currency
                      FROM journal_entry je
                      JOIN posting po ON po.journal_entry_id = je.id
                      JOIN account a ON a.id = po.account_id
                     WHERE je.entry_type = 'SETTLEMENT'
                       AND a.code <> 'SETTLEMENT-' || je.currency
                       AND a.code NOT LIKE CASE WHEN po.amount > 0 THEN 'DUE-TO-%' ELSE 'DUE-FROM-%' END
                    """),
            // A settled cycle with positions and no entry shows up here as well.
            new Check("S2", "settlement entry does not pay each bank its net position", """
                    SELECT 'cycle ' || cycle_id || ', bank ' || bank || ': position ' || coalesce(q.net_amount, 0)
                           || ', posted ' || coalesce(e.amount, 0)
                      FROM (SELECT s.cycle_id, s.bank_code AS bank, s.net_amount FROM settlement_position s
                             WHERE EXISTS (SELECT 1 FROM participant p WHERE p.code = s.bank_code)) q
                      FULL JOIN (SELECT c.id AS cycle_id, substring(a.code FROM '^DUE-(?:TO|FROM)-(.+)-[A-Z]{3}$') AS bank,
                                        sum(po.amount) AS amount
                                   FROM settlement_cycle c
                                   JOIN posting po ON po.journal_entry_id = c.journal_entry_id
                                   JOIN account a ON a.id = po.account_id
                                  WHERE a.code LIKE 'DUE-%' GROUP BY 1, 2) e USING (cycle_id, bank)
                     WHERE q.net_amount IS DISTINCT FROM e.amount
                    """),
            new Check("S2", "what the ledger owes a bank is not its cleared, unsettled payments", """
                    SELECT a.code || ': ledger ' || -b.balance || ', payments ' || coalesce(o.total, 0)
                      FROM account a
                      JOIN account_balance b ON b.account_id = a.id
                      LEFT JOIN (SELECT 'DUE-TO-' || creditor_agent || '-' || currency AS code, sum(amount) AS total
                                   FROM payment WHERE state = 'CLEARED' GROUP BY 1) o ON o.code = a.code
                     WHERE a.code LIKE 'DUE-TO-%' AND -b.balance <> coalesce(o.total, 0)
                    """),
            new Check("S2", "what the ledger says a bank owes is not its credited, unsettled payments", """
                    SELECT a.code || ': ledger ' || b.balance || ', incoming payments ' || coalesce(o.total, 0)
                      FROM account a
                      JOIN account_balance b ON b.account_id = a.id
                      LEFT JOIN (SELECT 'DUE-FROM-' || participant_code || '-' || currency AS code, sum(amount) AS total
                                   FROM incoming_payment WHERE state = 'CREDITED' GROUP BY 1) o ON o.code = a.code
                     WHERE a.code LIKE 'DUE-FROM-%' AND b.balance <> coalesce(o.total, 0)
                    """),
            new Check("S4", "settled cycle was not confirmed by the central bank", """
                    SELECT 'cycle ' || c.id || ': request is ' || coalesce(i.state, 'missing')
                           || CASE WHEN b.reference IS NULL THEN ', and the central bank knows nothing of it' ELSE '' END
                      FROM settlement_cycle c
                      LEFT JOIN settlement_instruction i ON i.cycle_id = c.id
                      LEFT JOIN central_bank_settlement b ON b.reference = 'settlement:' || c.id
                     WHERE c.closed_at IS NOT NULL AND c.status = 'SETTLED'
                       AND (i.state IS DISTINCT FROM 'CONFIRMED' OR b.reference IS NULL)
                    """),
            new Check("S4", "central bank moved other amounts than Settle settled", """
                    SELECT 'cycle ' || coalesce(s.cycle_id::text, '?') || ', bank ' || bank_code || ': settled '
                           || coalesce(s.net_amount, 0) || ', moved ' || coalesce(b.net_amount, 0)
                      FROM (SELECT p.cycle_id, 'settlement:' || p.cycle_id AS reference, p.bank_code, p.net_amount
                              FROM settlement_position p JOIN settlement_cycle c ON c.id = p.cycle_id WHERE c.closed_at IS NOT NULL) s
                      FULL JOIN (SELECT p.* FROM central_bank_position p
                                  WHERE NOT EXISTS (SELECT 1 FROM settlement_cycle c
                                                     WHERE 'settlement:' || c.id = p.reference AND c.status = 'OPEN')) b USING (reference, bank_code)
                     WHERE s.net_amount IS DISTINCT FROM b.net_amount
                    """),
            new Check("S3", "payment is outside the settlement cycle it was put in", """
                    SELECT 'payment ' || p.id || ' cleared at ' || p.cleared_at || ', cycle ' || c.id || ' is '
                           || c.opens_at || ' to ' || c.closes_at
                      FROM payment p JOIN settlement_cycle c ON c.id = p.settlement_cycle_id
                     WHERE p.cleared_at < c.opens_at OR p.cleared_at >= c.closes_at OR p.currency <> c.currency
                    """).forPayment(),
            new Check("S3", "cleared payment and its cycle disagree on whether it is settled", """
                    SELECT 'payment ' || p.id || ' is ' || p.state || ', cycle ' || coalesce(c.id || ' is ' || c.status, 'missing')
                      FROM payment p LEFT JOIN settlement_cycle c ON c.id = p.settlement_cycle_id
                     WHERE p.state IN ('CLEARED', 'SETTLED')
                       AND c.status IS DISTINCT FROM CASE p.state WHEN 'SETTLED' THEN 'SETTLED' ELSE 'OPEN' END
                    """).forPayment(),
            new Check("S3", "incoming payment and its cycle do not belong together", """
                    SELECT 'incoming payment ' || i.id || ' is ' || i.state || ' since ' || i.decided_at || ', cycle ' || c.id || ' is '
                           || c.status || ', ' || c.opens_at || ' to ' || c.closes_at
                      FROM incoming_payment i JOIN settlement_cycle c ON c.id = i.settlement_cycle_id
                     WHERE i.decided_at < c.opens_at OR i.decided_at >= c.closes_at OR i.currency <> c.currency
                        OR c.status <> CASE i.state WHEN 'SETTLED' THEN 'SETTLED' ELSE 'OPEN' END
                    """),
            new Check("I1", "a bank's reference was credited more than once", """
                    SELECT participant_code || ' ' || end_to_end_id || ': ' || count(*)
                      FROM incoming_payment WHERE state <> 'REJECTED'
                     GROUP BY participant_code, end_to_end_id HAVING count(*) > 1
                    """),
            // Also finds a second entry for one payment, because a payment has room for one only.
            new Check("I1", "ledger entry is not the credit of the incoming payment it names", """
                    SELECT 'entry ' || je.id || ' references ' || je.reference
                      FROM journal_entry je
                     WHERE je.reference LIKE 'incoming:%'
                       AND NOT EXISTS (SELECT 1 FROM incoming_payment i
                                        WHERE 'incoming:' || i.id = je.reference AND i.journal_entry_id = je.id)
                    """),
            new Check("I2", "incoming payment and its ledger entry disagree", """
                    SELECT 'incoming payment ' || i.id || ' is ' || i.state || ' ' || i.amount || ' for account ' || coalesce(i.account_id::text, 'nobody')
                           || ', entry has ' || coalesce(e.lines, 'nothing')
                      FROM incoming_payment i
                      LEFT JOIN (SELECT po.journal_entry_id AS id,
                                        string_agg(CASE WHEN a.code LIKE 'DUE-FROM-%' THEN a.code ELSE a.id::text END || ' ' || po.amount, ', '
                                                   ORDER BY po.amount DESC) AS lines
                                   FROM posting po JOIN account a ON a.id = po.account_id GROUP BY 1) e ON e.id = i.journal_entry_id
                     WHERE e.lines IS DISTINCT FROM CASE WHEN i.state <> 'REJECTED' THEN
                               'DUE-FROM-' || i.participant_code || '-' || i.currency || ' ' || i.amount || ', ' || i.account_id || ' ' || -i.amount END
                    """),
            new Check("I3", "history of an incoming payment does not lead to its state", """
                    SELECT 'incoming payment ' || i.id || ' is ' || i.state || ', history says ' || coalesce(h.states, 'nothing')
                      FROM incoming_payment i
                      LEFT JOIN (SELECT incoming_payment_id AS id, string_agg(what, ',' ORDER BY id) AS states
                                   FROM incoming_payment_event WHERE what <> 'REUSED_ID' GROUP BY 1) h ON h.id = i.id
                     WHERE h.states IS DISTINCT FROM CASE i.state WHEN 'SETTLED' THEN 'CREDITED,SETTLED' ELSE i.state END
                    """),
            new Check("I4", "incoming payment is returned more than once", """
                    SELECT 'incoming payment ' || r.incoming_payment_id || ': ' || count(*) || ' returns that did not fail'
                      FROM incoming_payment_return r JOIN payment p ON p.id = r.payment_id
                     WHERE p.state NOT IN ('REJECTED', 'REVERSED')
                     GROUP BY r.incoming_payment_id HAVING count(*) > 1
                    """),
            new Check("I4", "return does not send an incoming payment back to where it came from", """
                    SELECT 'payment ' || p.id || ' as the return of ' || i.id
                      FROM incoming_payment_return r
                      JOIN payment p ON p.id = r.payment_id
                      JOIN incoming_payment i ON i.id = r.incoming_payment_id
                     WHERE i.state = 'REJECTED'
                        OR (p.payer_account_id, p.creditor_agent, p.creditor_account, p.amount, p.currency)
                           IS DISTINCT FROM (i.account_id, i.participant_code, i.debtor_account, i.amount, i.currency)
                    """),
            new Check("S3", "settlement cycles of a currency overlap or leave a gap", """
                    SELECT 'cycle ' || id || ' opens at ' || opens_at || ', the one before closes at ' || previous
                      FROM (SELECT id, opens_at, lag(closes_at) OVER (PARTITION BY currency ORDER BY opens_at) AS previous
                              FROM settlement_cycle) c
                     WHERE previous <> opens_at
                    """),
            new Check("V3", "statement line was neither matched nor raised as an exception", """
                    SELECT 'line ' || l.id || ' of statement ' || s.statement_id
                      FROM statement_line l JOIN participant_statement s ON s.id = l.statement_id
                     WHERE NOT EXISTS (SELECT 1 FROM reconciliation_item i WHERE i.statement_line_id = l.id)
                    """),
            // An earlier NOT_CLEARED_HERE does not count: once the payment has cleared, its line must be matched.
            new Check("V3", "payment in a reconciled cycle was neither matched nor raised as an exception", """
                    SELECT 'payment ' || p.id || ' in statement ' || s.statement_id
                      FROM participant_statement s
                      JOIN payment p ON p.settlement_cycle_id = s.cycle_id AND p.creditor_agent = s.participant_code
                     WHERE NOT EXISTS (SELECT 1 FROM reconciliation_item i
                                        WHERE i.payment_id = p.id AND i.result <> 'NOT_CLEARED_HERE')
                    """),
            new Check("V3", "incoming payment in a reconciled cycle was neither matched nor raised as an exception", """
                    SELECT 'incoming payment ' || p.id || ' in statement ' || s.statement_id
                      FROM participant_statement s
                      JOIN incoming_payment p ON p.settlement_cycle_id = s.cycle_id AND p.participant_code = s.participant_code
                     WHERE NOT EXISTS (SELECT 1 FROM reconciliation_item i WHERE i.incoming_payment_id = p.id)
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
                    """),
            new Check("V3", "settlement cycle is overdue", """
                    SELECT 'cycle ' || id || ' closed at ' || closes_at || ' and is not settled'
                      FROM settlement_cycle
                     WHERE status = 'OPEN' AND closes_at <= now() - :limit * interval '1 millisecond'
                    """),
            new Check("V3", "bank has not delivered the statement of a settled cycle", """
                    SELECT 'cycle ' || c.id || ', bank ' || p.code
                      FROM settlement_cycle c JOIN participant p ON p.created_at < c.closes_at
                     WHERE c.status = 'SETTLED' AND c.settled_at <= now() - :limit * interval '1 millisecond'
                       AND NOT EXISTS (SELECT 1 FROM participant_statement s
                                        WHERE s.cycle_id = c.id AND s.participant_code = p.code)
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
     * Everything that can be said about one payment and its customers, in a few index lookups however much
     * else there is. Totals over all payments, such as the money in transit, are left to {@link #check()}.
     */
    public List<Violation> check(UUID payment) {
        return CHECKS.stream().filter(check -> check.scope() != Scope.EVERYTHING)
                .flatMap(check -> run(new Check(check.id(), check.description(), check.narrowed()), Map.of("payment", payment)).stream()).toList();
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
