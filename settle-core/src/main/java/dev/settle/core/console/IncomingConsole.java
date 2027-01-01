package dev.settle.core.console;

import com.fasterxml.jackson.annotation.JsonIgnore;
import dev.settle.core.incoming.ReturnIncoming;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads what the console shows of payments that other banks sent. */
@Component
public class IncomingConsole {

    private static final String SELECT = """
            SELECT p.*, a.name AS creditor_name
              FROM incoming_payment p LEFT JOIN account a ON a.id = p.account_id
            """;

    /**
     * @param creditor the customer who is paid; null if the bank named no account that exists
     * @param messageId the bank's id for the message, and {@code endToEndId} its reference for the payment
     * @param reasonCode why it was turned away
     * @param settlementCycleId the cycle in which the bank pays for it
     */
    public record Incoming(UUID id, String bankCode, String state, String amount, String currency, String debtorName,
                           String creditor, String creditorAccount, String reference, String messageId, String endToEndId,
                           String reasonCode, String reason, Instant expiresAt, Instant decidedAt, Long settlementCycleId,
                           @JsonIgnore boolean fromKnownAccount) {}

    /** @param what CREDITED, REJECTED, SETTLED, or REUSED_ID for other content under the same message id */
    public record Event(Instant at, String what, String detail) {}

    /**
     * @param entries the ledger entry that credited it; none if it was rejected
     * @param returns attempts to send the money back, the first one first
     * @param returnable whether it can be sent back now
     */
    public record History(Incoming payment, List<Event> events, List<LedgerEntry> entries, List<ReturnIncoming.Return> returns,
                          boolean returnable) {}

    private final JdbcClient jdbc;
    private final LedgerEntries ledgerEntries;
    private final ReturnIncoming returns;

    IncomingConsole(JdbcClient jdbc, LedgerEntries ledgerEntries, ReturnIncoming returns) {
        this.jdbc = jdbc;
        this.returns = returns;
        this.ledgerEntries = ledgerEntries;
    }

    /** Newest first. */
    public List<Incoming> latest(int limit) {
        return jdbc.sql(SELECT + " ORDER BY p.received_at DESC, p.id LIMIT ?").param(limit).query(IncomingConsole::map).list();
    }

    /** Payments a bank calls by this message id or reference, which is what it names when it asks about one. */
    public List<Incoming> named(String reference, int limit) {
        return jdbc.sql(SELECT + " WHERE p.message_id = :name OR p.end_to_end_id = :name ORDER BY p.received_at DESC, p.id LIMIT :limit")
                .param("name", reference).param("limit", limit).query(IncomingConsole::map).list();
    }

    public Optional<History> history(UUID id) {
        return jdbc.sql(SELECT + " WHERE p.id = ?").param(id).query(IncomingConsole::map).optional()
                .map(payment -> {
                    List<ReturnIncoming.Return> attempts = returns.of(id);
                    return new History(payment, events(id), ledgerEntries.ofIncomingPayment(id), attempts, !payment.state().equals("REJECTED")
                            && payment.fromKnownAccount() && attempts.stream().allMatch(attempt -> attempt.state() == ReturnIncoming.State.FAILED));
                });
    }

    private List<Event> events(UUID id) {
        return jdbc.sql("SELECT occurred_at, what, detail FROM incoming_payment_event WHERE incoming_payment_id = ? ORDER BY id")
                .param(id).query((rs, row) -> new Event(rs.getTimestamp("occurred_at").toInstant(), rs.getString("what"),
                        rs.getString("detail"))).list();
    }

    private static Incoming map(ResultSet rs, int row) throws SQLException {
        String currency = rs.getString("currency");
        return new Incoming(rs.getObject("id", UUID.class), rs.getString("participant_code"), rs.getString("state"),
                PaymentSummary.major(rs.getLong("amount"), currency), currency, rs.getString("debtor_name"),
                rs.getString("creditor_name"), rs.getString("creditor_account"), rs.getString("reference"),
                rs.getString("message_id"), rs.getString("end_to_end_id"), rs.getString("reason_code"), rs.getString("reason"),
                rs.getTimestamp("expires_at") == null ? null : rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("decided_at").toInstant(), rs.getObject("settlement_cycle_id", Long.class),
                rs.getString("debtor_account") != null);
    }
}
