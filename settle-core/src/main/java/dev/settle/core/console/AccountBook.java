package dev.settle.core.console;

import dev.settle.core.payments.PaymentService;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Customers' accounts and their statements, straight from the ledger. */
@Component
public class AccountBook {

    /** @param balance as the customer sees it */
    public record Customer(long id, String code, String name, String currency, String balance) {}

    /**
     * One movement on an account.
     *
     * @param direction DEBIT if money left the account, CREDIT if it arrived, as on a bank statement
     * @param description what it was, in words
     * @param counterparty the other side; null for a synthetic deposit
     * @param balanceAfter the balance right after it
     */
    public record Line(long id, Instant at, String type, String direction, String amount, String balanceAfter, String description,
                       String counterparty, String reference, UUID paymentId, UUID incomingPaymentId) {}

    private record Posting(long id, long amount, String currency, int sign, long balanceAfter, String type, String entryReference, Instant at) {}

    private record Origin(String payer, String payee, String reference, boolean returns) {}

    private static final String PAYMENT = "payment:";
    private static final String INCOMING = "incoming:";

    private final JdbcClient jdbc;

    AccountBook(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Customers' accounts, the newest first.
     *
     * @param search the beginning of a name or code; null for all
     * @param ids only these; null for all
     */
    public Page<Customer> customers(String search, Collection<Long> ids, String cursor, int size) {
        List<String> where = new ArrayList<>(List.of("a.code LIKE '" + PaymentService.CUSTOMER_ACCOUNT_PREFIX + "%'"));
        Map<String, Object> params = new HashMap<>();
        if (search != null && !search.isBlank()) {
            where.add("(lower(a.name) LIKE :search OR lower(a.code) LIKE :search)");
            params.put("search", PaymentBrowser.beginning(search));
        }
        if (ids != null) {
            where.add("a.id = ANY(:ids)");
            params.put("ids", ids.toArray(Long[]::new));
        }
        if (cursor != null) {
            where.add("a.id < :before");
            params.put("before", Page.number(cursor));
        }
        List<Customer> rows = jdbc.sql("""
                        SELECT a.id, a.code, a.name, a.currency, b.balance * b.normal_sign AS balance
                          FROM account a JOIN account_balance b ON b.account_id = a.id
                         WHERE %s ORDER BY a.id DESC LIMIT :limit
                        """.formatted(String.join(" AND ", where)))
                .params(params).param("limit", size + 1)
                .query((rs, row) -> new Customer(rs.getLong("id"), rs.getString("code"), rs.getString("name"), rs.getString("currency"),
                        major(rs.getLong("balance"), rs.getString("currency")))).list();
        return Page.of(rows, size, last -> Page.number(last.id()));
    }

    /**
     * Movements on an account, the newest first. Three queries, however long the page is.
     *
     * <p>The balance after a movement is today's balance without everything that came later. Both are
     * read in one statement, so a payment made at the same moment is in both or in neither.
     *
     * @param from at this time or later, {@code to} before this time; null for no limit
     */
    public Page<Line> statement(long accountId, Instant from, Instant to, String cursor, int size) {
        List<Posting> postings = jdbc.sql("""
                        WITH page AS (
                            SELECT p.id, p.amount, e.entry_type, e.reference, e.created_at
                              FROM posting p JOIN journal_entry e ON e.id = p.journal_entry_id
                             WHERE p.account_id = :account AND p.id < :before
                               AND (CAST(:from AS timestamptz) IS NULL OR e.created_at >= :from)
                               AND (CAST(:to AS timestamptz) IS NULL OR e.created_at < :to)
                             ORDER BY p.id DESC LIMIT :limit),
                        later AS (
                            SELECT id, sum(amount) OVER (ORDER BY id DESC) - amount AS total
                              FROM posting WHERE account_id = :account AND id >= (SELECT min(id) FROM page))
                        SELECT page.*, a.currency, b.normal_sign, b.balance - later.total AS balance_after
                          FROM page JOIN later ON later.id = page.id
                          JOIN account a ON a.id = :account
                          JOIN account_balance b ON b.account_id = a.id
                         ORDER BY page.id DESC
                        """)
                .param("account", accountId).param("before", cursor == null ? Long.MAX_VALUE : Page.number(cursor))
                .param("from", from == null ? null : Timestamp.from(from), Types.TIMESTAMP)
                .param("to", to == null ? null : Timestamp.from(to), Types.TIMESTAMP)
                .param("limit", size + 1)
                .query((rs, row) -> new Posting(rs.getLong("id"), rs.getLong("amount"), rs.getString("currency"), rs.getInt("normal_sign"),
                        rs.getLong("balance_after"), rs.getString("entry_type"), rs.getString("reference"),
                        rs.getTimestamp("created_at").toInstant())).list();
        Map<UUID, Origin> payments = payments(ids(postings, PAYMENT));
        Map<UUID, Origin> incoming = incoming(ids(postings, INCOMING));
        List<Line> lines = postings.stream().map(posting -> line(posting, payments, incoming)).toList();
        return Page.of(lines, size, last -> Page.number(last.id()));
    }

    private static Line line(Posting posting, Map<UUID, Origin> payments, Map<UUID, Origin> incoming) {
        UUID payment = id(posting.entryReference(), PAYMENT);
        UUID received = id(posting.entryReference(), INCOMING);
        Origin origin = payment != null ? payments.get(payment) : received != null ? incoming.get(received) : null;
        long moved = posting.amount() * posting.sign(); // as the customer sees it
        String counterparty = origin == null ? null : switch (posting.type()) {
            case "ON_US_TRANSFER" -> moved < 0 ? origin.payee() : origin.payer();
            case "INCOMING_CREDITED" -> origin.payer();
            default -> origin.payee();
        };
        String description = switch (posting.type()) {
            case "ON_US_TRANSFER" -> moved < 0 ? "Payment to" : "Payment from";
            case "PAYMENT_ACCEPTED" -> origin != null && origin.returns() ? "Return to" : "Payment to";
            case "PAYMENT_REVERSED" -> origin != null && origin.returns() ? "Return failed, money back from" : "Refund of payment to";
            case "INCOMING_CREDITED" -> "Payment from";
            case "SIMULATED_DEPOSIT" -> "Synthetic deposit";
            default -> posting.type();
        };
        return new Line(posting.id(), posting.at(), posting.type(), moved < 0 ? "DEBIT" : "CREDIT",
                major(Math.absExact(moved), posting.currency()), major(posting.balanceAfter() * posting.sign(), posting.currency()),
                description, counterparty, origin == null ? null : origin.reference(), payment, received);
    }

    private Map<UUID, Origin> payments(UUID[] ids) {
        Map<UUID, Origin> found = new HashMap<>();
        if (ids.length > 0) {
            jdbc.sql("""
                            SELECT p.id, payer.name AS payer, coalesce(payee.name, p.creditor_agent || ' ' || p.creditor_account) AS payee,
                                   p.reference, EXISTS (SELECT 1 FROM incoming_payment_return r WHERE r.payment_id = p.id) AS returns
                              FROM payment p JOIN account payer ON payer.id = p.payer_account_id
                              LEFT JOIN account payee ON payee.id = p.payee_account_id
                             WHERE p.id = ANY(:ids)
                            """)
                    .param("ids", ids)
                    .query((rs, row) -> Map.entry(rs.getObject("id", UUID.class), new Origin(rs.getString("payer"), rs.getString("payee"),
                            rs.getString("reference"), rs.getBoolean("returns")))).list()
                    .forEach(entry -> found.put(entry.getKey(), entry.getValue()));
        }
        return found;
    }

    private Map<UUID, Origin> incoming(UUID[] ids) {
        Map<UUID, Origin> found = new HashMap<>();
        if (ids.length > 0) {
            jdbc.sql("""
                            SELECT id, coalesce(debtor_name || ', ', '') || participant_code AS payer, creditor_account, reference
                              FROM incoming_payment WHERE id = ANY(:ids)
                            """)
                    .param("ids", ids)
                    .query((rs, row) -> Map.entry(rs.getObject("id", UUID.class), new Origin(rs.getString("payer"), rs.getString("creditor_account"),
                            rs.getString("reference"), false))).list()
                    .forEach(entry -> found.put(entry.getKey(), entry.getValue()));
        }
        return found;
    }

    private static UUID[] ids(List<Posting> postings, String prefix) {
        return postings.stream().map(posting -> id(posting.entryReference(), prefix)).filter(java.util.Objects::nonNull).distinct().toArray(UUID[]::new);
    }

    private static UUID id(String reference, String prefix) {
        return reference != null && reference.startsWith(prefix) ? UUID.fromString(reference.substring(prefix.length())) : null;
    }

    private static String major(long minorUnits, String currency) {
        return PaymentSummary.major(minorUnits, currency);
    }
}
