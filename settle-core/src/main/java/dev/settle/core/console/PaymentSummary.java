package dev.settle.core.console;

import dev.settle.core.ledger.Money;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;

/**
 * A payment as a person recognises it: who pays whom, how much, and where it stands.
 *
 * @param changedAt when it got its state, by which the finished ones are ordered
 * @param payeeBank the other bank it goes to; null if the payee has an account here
 */
public record PaymentSummary(UUID id, String state, String payer, String payee, String payeeBank, String amount, String currency,
                             String rejectionReason, Instant createdAt, Instant changedAt) {

    /** Everything a summary needs; callers add WHERE and ORDER BY. */
    static final String SELECT = """
            SELECT p.id, p.state, payer.name AS payer, p.amount, p.currency, p.rejection_reason, p.created_at, p.updated_at,
                   coalesce(payee.name, p.creditor_agent || ' ' || p.creditor_account) AS payee, p.creditor_agent
              FROM payment p
              JOIN account payer ON payer.id = p.payer_account_id
              LEFT JOIN account payee ON payee.id = p.payee_account_id
            """;

    static final RowMapper<PaymentSummary> MAPPER = (rs, row) -> new PaymentSummary(
            rs.getObject("id", UUID.class), rs.getString("state"), rs.getString("payer"), rs.getString("payee"),
            rs.getString("creditor_agent"),
            major(rs.getLong("amount"), rs.getString("currency")), rs.getString("currency"),
            rs.getString("rejection_reason"), rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());

    static String major(long minorUnits, String currency) {
        return Money.of(minorUnits, Currency.getInstance(currency)).toMajorUnits().toPlainString();
    }
}
