package dev.settle.core.console;

import dev.settle.core.console.Page.PaymentCursor;
import dev.settle.core.customers.Customer;
import dev.settle.core.customers.Customers;
import dev.settle.core.ledger.Money;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** What one customer sees of their own money: what they sent and what they got, newest first. */
@Component
public class CustomerStatement {

    /** The pretend money of a new account has no payment behind it. */
    private static final UUID OPENING = new UUID(0, 0);

    /**
     * @param direction OUT, IN, or OPENING for the pretend money of a new account
     * @param bank where the other side has its account; null for OPENING
     * @param account the other side's account number, if Settle knows it. Never a name.
     * @param note what the customer wrote beside it, for themselves
     * @param sentBack whether an operator returned money with it that had come in
     */
    public record Line(UUID id, String direction, String state, String amount, String bank, String account, String note,
                       String rejectionReason, Instant at, boolean sentBack) {}

    /** Which payments to list. */
    public enum Show {
        ALL("true"), IN("direction <> 'OUT'"), OUT("direction = 'OUT'"),
        ON_ITS_WAY("direction = 'OUT' AND state IN ('RECEIVED', 'ACCEPTED', 'ROUTED', 'UNKNOWN')"),
        FAILED("direction = 'OUT' AND state IN ('REJECTED', 'REVERSED')");

        private final String condition;

        Show(String condition) {
            this.condition = condition;
        }
    }

    /**
     * One movement in the ledger. A payment that was refunded has two.
     *
     * @param payment what it belongs to; null for what has no payment, such as the pretend money
     */
    public record Movement(long id, Instant at, String type, String direction, String amount, String balanceAfter, Line payment) {}

    private final JdbcClient jdbc;
    private final AccountBook book;

    CustomerStatement(JdbcClient jdbc, AccountBook book) {
        this.jdbc = jdbc;
        this.book = book;
    }

    /** @param search part of an account number, a bank's code or a note; null for all */
    public Page<Line> payments(Customer customer, Show show, String search, String cursor, int size) {
        List<String> where = new ArrayList<>(List.of(show.condition));
        Map<String, Object> params = new HashMap<>();
        if (search != null && !search.isBlank()) {
            where.add("position(lower(:search) IN lower(concat_ws(' ', account, bank, note))) > 0");
            params.put("search", search.strip());
        }
        if (cursor != null) {
            PaymentCursor last = PaymentCursor.read(cursor);
            where.add("(at, id) < (:at, :id)");
            params.put("at", Timestamp.from(last.createdAt()));
            params.put("id", last.id());
        }
        List<Line> lines = lines(customer, String.join(" AND ", where), params, size + 1);
        return Page.of(lines, size, last -> new PaymentCursor(last.at(), last.id()).text());
    }

    /** Those of these payments that are the customer's. Anybody else's are as if they did not exist. */
    public List<Line> payments(Customer customer, Collection<UUID> ids) {
        return ids.isEmpty() ? List.of() : lines(customer, "id = ANY(:ids)", Map.of("ids", ids.toArray(UUID[]::new)), ids.size());
    }

    /** What the ledger has moved on the customer's account, with the balance after each movement. */
    public Page<Movement> movements(Customer customer, Instant from, Instant to, String cursor, int size) {
        Page<AccountBook.Line> page = book.statement(customer.account().id().value(), from, to, cursor, size);
        List<UUID> ids = page.items().stream().map(CustomerStatement::payment).filter(java.util.Objects::nonNull).distinct().toList();
        Map<UUID, Line> payments = payments(customer, ids).stream().collect(Collectors.toMap(Line::id, line -> line));
        // The book knows names and the bank's words. A customer gets account numbers, as in the list of payments.
        return new Page<>(page.items().stream().map(line -> new Movement(line.id(), line.at(), line.type(), line.direction(),
                line.amount(), line.balanceAfter(), payment(line) == null ? null : payments.get(payment(line)))).toList(), page.next());
    }

    /** What has left the account and has not arrived yet. It comes back if the other bank does not take it. */
    public Money onItsWay(Customer customer) {
        return Money.of(jdbc.sql("SELECT coalesce(sum(amount), 0)::bigint FROM payment WHERE payer_account_id = ? AND next_check_at IS NOT NULL")
                .param(customer.account().id().value()).query(Long.class).single(), Customers.CURRENCY);
    }

    private static UUID payment(AccountBook.Line line) {
        return line.paymentId() != null ? line.paymentId() : line.incomingPaymentId();
    }

    private List<Line> lines(Customer customer, String where, Map<String, ?> params, int limit) {
        return jdbc.sql("""
                        SELECT * FROM (
                            SELECT p.id, 'OUT' AS direction, p.state, p.amount, p.currency, p.creditor_agent AS bank,
                                   coalesce(p.creditor_account, payee.code) AS account, n.note, p.rejection_reason, p.created_at AS at,
                                   EXISTS (SELECT FROM incoming_payment_return r WHERE r.payment_id = p.id) AS sent_back
                              FROM payment p LEFT JOIN account payee ON payee.id = p.payee_account_id
                              LEFT JOIN customer_payment_note n ON n.payment_id = p.id AND n.customer_id = :customer
                             WHERE p.payer_account_id = :account
                            UNION ALL
                            SELECT p.id, 'IN', p.state, p.amount, p.currency, NULL, payer.code, NULL, NULL, p.created_at, false
                              FROM payment p JOIN account payer ON payer.id = p.payer_account_id
                             WHERE p.payee_account_id = :account AND p.state = 'COMPLETED'
                            UNION ALL
                            SELECT i.id, 'IN', i.state, i.amount, i.currency, i.participant_code, NULL, NULL, NULL, i.decided_at, false
                              FROM incoming_payment i
                             WHERE i.account_id = :account AND i.state <> 'REJECTED'
                            UNION ALL
                            SELECT :opening, 'OPENING', 'COMPLETED', p.amount * -1, e.currency, NULL, NULL, NULL, NULL, e.created_at, false
                              FROM journal_entry e JOIN posting p ON p.journal_entry_id = e.id AND p.account_id = :account
                             WHERE e.reference = :reference AND e.entry_type = 'SIGN_UP_CREDIT') line
                         WHERE %s ORDER BY at DESC, id DESC LIMIT :limit
                        """.formatted(where))
                .params(params)
                .param("customer", customer.id()).param("opening", OPENING, Types.OTHER)
                .param("account", customer.account().id().value())
                .param("reference", Customers.reference(customer.account().code()))
                .param("limit", limit)
                .query((rs, row) -> new Line(rs.getObject("id", UUID.class), rs.getString("direction"), rs.getString("state"),
                        PaymentSummary.major(rs.getLong("amount"), rs.getString("currency")), rs.getString("bank"), rs.getString("account"),
                        rs.getString("note"), rs.getString("rejection_reason"), rs.getTimestamp("at").toInstant(), rs.getBoolean("sent_back")))
                .list();
    }
}
