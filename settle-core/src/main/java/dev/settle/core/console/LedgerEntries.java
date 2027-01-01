package dev.settle.core.console;

import dev.settle.core.payments.PaymentService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads journal entries with both sides of every movement. Amounts are signed in the ledger: debits are positive. */
@Component
class LedgerEntries {

    private static final String SELECT = """
            SELECT e.id, e.entry_type, e.currency, e.created_at, a.name, a.code, p.amount
              FROM journal_entry e
              JOIN posting p ON p.journal_entry_id = e.id
              JOIN account a ON a.id = p.account_id
            """;

    private final JdbcClient jdbc;

    LedgerEntries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Oldest first. A payment that was rejected has none. */
    List<LedgerEntry> ofPayment(UUID paymentId) {
        return jdbc.sql(SELECT + " WHERE e.reference = ? ORDER BY e.id, p.id")
                .param("payment:" + paymentId).query(ENTRIES);
    }

    List<LedgerEntry> ofIncomingPayment(UUID id) {
        return jdbc.sql(SELECT + " WHERE e.reference = ? ORDER BY e.id, p.id")
                .param("incoming:" + id).query(ENTRIES);
    }

    Optional<LedgerEntry> find(long id) {
        return jdbc.sql(SELECT + " WHERE e.id = ? ORDER BY p.id").param(id).query(ENTRIES).stream().findFirst();
    }

    /** One row per posting, with the postings of an entry next to each other. */
    private static final ResultSetExtractor<List<LedgerEntry>> ENTRIES = rs -> {
        List<LedgerEntry> entries = new ArrayList<>();
        while (rs.next()) {
            if (entries.isEmpty() || entries.getLast().id() != rs.getLong("id")) {
                entries.add(new LedgerEntry(rs.getLong("id"), rs.getString("entry_type"), rs.getString("currency"),
                        rs.getTimestamp("created_at").toInstant(), new ArrayList<>()));
            }
            entries.getLast().lines().add(line(rs));
        }
        return entries;
    };

    private static LedgerEntry.Line line(ResultSet rs) throws SQLException {
        long amount = rs.getLong("amount");
        String shown = PaymentSummary.major(Math.absExact(amount), rs.getString("currency"));
        return new LedgerEntry.Line(rs.getString("name"), amount > 0 ? shown : null, amount < 0 ? shown : null,
                rs.getString("code").startsWith(PaymentService.CUSTOMER_ACCOUNT_PREFIX));
    }
}
