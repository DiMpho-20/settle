package dev.settle.core.console;

import dev.settle.core.payments.PaymentState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Finds payments, page by page, with one query for each page. */
@Component
public class PaymentBrowser {

    /**
     * @param payerAccountId null only where the caller may not know it
     * @param payer the payer's name, and {@code payee} the payee's, or the bank and account it goes to
     * @param payeeBank null if the payee has an account here, as {@code payeeAccountId} is null if not
     * @param returnsIncomingPayment the incoming payment that this one returns; null for all others
     */
    public record Listed(UUID id, String state, Long payerAccountId, String payer, Long payeeAccountId, String payee, String payeeBank,
                         String amount, String currency, String reference, String rejectionReason, UUID returnsIncomingPayment,
                         Instant createdAt, Instant updatedAt) {}

    /**
     * What to look for. Everything that is null or empty is left open.
     *
     * @param states in one of these
     * @param from made at this time or later
     * @param to made before this time
     * @param reference the beginning of the reference, in any case
     * @param ofAccounts paid by or to one of these accounts; unlike the others, an empty set finds nothing
     */
    public record Filter(Set<PaymentState> states, Instant from, Instant to, Long payer, Long payee, String bank, String reference,
                         Collection<Long> ofAccounts, boolean oldestFirst) {}

    private static final String SELECT = """
            SELECT p.id, p.state, p.payer_account_id, payer.name AS payer, p.payee_account_id, p.creditor_agent,
                   coalesce(payee.name, p.creditor_agent || ' ' || p.creditor_account) AS payee, p.amount, p.currency, p.reference,
                   p.rejection_reason, r.incoming_payment_id, p.created_at, p.updated_at
              FROM payment p
              JOIN account payer ON payer.id = p.payer_account_id
              LEFT JOIN account payee ON payee.id = p.payee_account_id
              LEFT JOIN incoming_payment_return r ON r.payment_id = p.id
            """;

    private final JdbcClient jdbc;

    PaymentBrowser(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** @param size at most {@link Page#MAX_SIZE} */
    public Page<Listed> find(Filter filter, String cursor, int size) {
        List<String> where = new ArrayList<>();
        Map<String, Object> params = new HashMap<>();
        add(where, params, "p.state = ANY(:states)", "states", filter.states() == null || filter.states().isEmpty() ? null
                : filter.states().stream().map(Enum::name).toArray(String[]::new));
        add(where, params, "p.created_at >= :from", "from", filter.from() == null ? null : Timestamp.from(filter.from()));
        add(where, params, "p.created_at < :to", "to", filter.to() == null ? null : Timestamp.from(filter.to()));
        add(where, params, "p.payer_account_id = :payer", "payer", filter.payer());
        add(where, params, "p.payee_account_id = :payee", "payee", filter.payee());
        add(where, params, "p.creditor_agent = :bank", "bank", filter.bank());
        add(where, params, "lower(p.reference) LIKE :reference", "reference", filter.reference() == null ? null : beginning(filter.reference()));
        add(where, params, "(p.payer_account_id = ANY(:accounts) OR p.payee_account_id = ANY(:accounts))", "accounts",
                filter.ofAccounts() == null ? null : filter.ofAccounts().toArray(Long[]::new));
        if (cursor != null) {
            Page.PaymentCursor after = Page.PaymentCursor.read(cursor);
            where.add("(p.created_at, p.id) " + (filter.oldestFirst() ? ">" : "<") + " (:afterTime, :afterId)");
            params.put("afterTime", Timestamp.from(after.createdAt()));
            params.put("afterId", after.id());
        }
        String order = filter.oldestFirst() ? "ASC" : "DESC";
        List<Listed> rows = jdbc.sql(SELECT + (where.isEmpty() ? "" : " WHERE " + String.join(" AND ", where))
                        + " ORDER BY p.created_at " + order + ", p.id " + order + " LIMIT :limit")
                .params(params).param("limit", size + 1).query(PaymentBrowser::map).list();
        return Page.of(rows, size, last -> new Page.PaymentCursor(last.createdAt(), last.id()).text());
    }

    private static void add(List<String> where, Map<String, Object> params, String condition, String name, Object value) {
        if (value != null) {
            where.add(condition);
            params.put(name, value);
        }
    }

    /** A LIKE pattern for texts that begin like this. What the caller typed is not a pattern. */
    static String beginning(String text) {
        return text.strip().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    private static Listed map(ResultSet rs, int row) throws SQLException {
        return new Listed(rs.getObject("id", UUID.class), rs.getString("state"), rs.getLong("payer_account_id"), rs.getString("payer"),
                rs.getObject("payee_account_id", Long.class), rs.getString("payee"), rs.getString("creditor_agent"),
                PaymentSummary.major(rs.getLong("amount"), rs.getString("currency")), rs.getString("currency"), rs.getString("reference"),
                rs.getString("rejection_reason"), rs.getObject("incoming_payment_id", UUID.class),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }
}
