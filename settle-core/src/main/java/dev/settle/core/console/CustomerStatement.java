package dev.settle.core.console;

import dev.settle.core.customers.Customer;
import dev.settle.core.customers.Customers;
import dev.settle.core.ledger.Money;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** What one customer sees of their own money: what they sent and what they got, newest first. */
@Component
public class CustomerStatement {

    static final int LINES = 50;

    /**
     * @param direction OUT, IN, or OPENING for the pretend money of a new account
     * @param bank where the other side has its account; null for OPENING
     * @param account the other side's account number, if Settle knows it. Never a name.
     * @param sentBack whether an operator returned money with it that had come in
     */
    public record Line(String id, String direction, String state, String amount, String bank, String account,
                       String rejectionReason, Instant at, boolean sentBack) {}

    private final JdbcClient jdbc;

    CustomerStatement(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Line> of(Customer customer) {
        return jdbc.sql("""
                        (SELECT p.id::text AS id, 'OUT' AS direction, p.state, p.amount, p.currency, p.creditor_agent AS bank,
                                coalesce(p.creditor_account, payee.code) AS account, p.rejection_reason, p.created_at AS at,
                                EXISTS (SELECT FROM incoming_payment_return r WHERE r.payment_id = p.id) AS sent_back
                           FROM payment p LEFT JOIN account payee ON payee.id = p.payee_account_id
                          WHERE p.payer_account_id = :account ORDER BY p.created_at DESC LIMIT :lines)
                        UNION ALL
                        (SELECT p.id::text, 'IN', p.state, p.amount, p.currency, NULL, payer.code, NULL, p.created_at, false
                           FROM payment p JOIN account payer ON payer.id = p.payer_account_id
                          WHERE p.payee_account_id = :account AND p.state = 'COMPLETED' ORDER BY p.created_at DESC LIMIT :lines)
                        UNION ALL
                        (SELECT i.id::text, 'IN', i.state, i.amount, i.currency, i.participant_code, NULL, NULL, i.decided_at, false
                           FROM incoming_payment i
                          WHERE i.account_id = :account AND i.state <> 'REJECTED' ORDER BY i.decided_at DESC LIMIT :lines)
                        UNION ALL
                        (SELECT 'opening', 'OPENING', 'COMPLETED', p.amount * -1, e.currency, NULL, NULL, NULL, e.created_at, false
                           FROM journal_entry e JOIN posting p ON p.journal_entry_id = e.id AND p.account_id = :account
                          WHERE e.reference = :reference AND e.entry_type = 'SIGN_UP_CREDIT')
                        ORDER BY at DESC, id LIMIT :lines
                        """)
                .param("account", customer.account().id().value())
                .param("reference", Customers.reference(customer.account().code()))
                .param("lines", LINES)
                .query((rs, row) -> new Line(rs.getString("id"), rs.getString("direction"), rs.getString("state"),
                        Money.of(rs.getLong("amount"), Currency.getInstance(rs.getString("currency"))).toMajorUnits().toPlainString(),
                        rs.getString("bank"), rs.getString("account"), rs.getString("rejection_reason"), rs.getTimestamp("at").toInstant(),
                        rs.getBoolean("sent_back")))
                .list();
    }
}
