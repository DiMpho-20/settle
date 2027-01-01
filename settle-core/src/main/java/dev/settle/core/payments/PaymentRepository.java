package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.Money;
import dev.settle.core.observability.PaymentContext;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentRepository {

    private static final RowMapper<Payment> PAYMENT = (rs, row) -> {
        Long entry = rs.getObject("journal_entry_id", Long.class);
        return new Payment(
                rs.getObject("id", UUID.class),
                PaymentState.valueOf(rs.getString("state")),
                new AccountId(rs.getLong("payer_account_id")),
                rs.getObject("payee_account_id", Long.class) == null ? null : new AccountId(rs.getLong("payee_account_id")),
                rs.getString("creditor_agent") == null ? null : new Beneficiary(
                        rs.getString("creditor_agent"), rs.getString("creditor_account"), rs.getString("creditor_name")),
                Money.of(rs.getLong("amount"), Currency.getInstance(rs.getString("currency"))),
                rs.getString("reference"),
                rs.getString("rejection_reason"),
                entry == null ? null : new JournalEntryId(entry),
                rs.getTimestamp("created_at").toInstant(),
                rs.getInt("enquiry_count"),
                rs.getString("correlation_id"),
                rs.getObject("instruction_lifetime_ms", Integer.class) == null ? null
                        : Duration.ofMillis(rs.getInt("instruction_lifetime_ms")));
    };

    private final JdbcClient jdbc;
    private final PaymentMetrics metrics;

    PaymentRepository(JdbcClient jdbc, PaymentMetrics metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    /** The journal entry reference that ties ledger entries to a payment. */
    static String reference(UUID paymentId) {
        return "payment:" + paymentId;
    }

    void insert(UUID id, SubmitPayment command, PaymentContext.Origin origin) {
        jdbc.sql("""
                        INSERT INTO payment (id, state, payer_account_id, payee_account_id, creditor_agent,
                                             creditor_account, creditor_name, amount, currency, reference,
                                             correlation_id, traceparent, instruction_lifetime_ms)
                        VALUES (:id, 'RECEIVED', :payer, :payee, :agent, :account, :name, :amount, :currency, :reference,
                                :correlation, :traceparent, :lifetime)
                        """)
                .param("id", id)
                .param("payer", command.payer().value())
                .param("payee", command.payee() == null ? null : command.payee().value())
                .param("agent", command.beneficiary() == null ? null : command.beneficiary().bankCode())
                .param("account", command.beneficiary() == null ? null : command.beneficiary().accountNumber())
                .param("name", command.beneficiary() == null ? null : command.beneficiary().name())
                .param("amount", command.amount().minorUnits())
                .param("currency", command.amount().currency().getCurrencyCode())
                .param("reference", command.reference())
                .param("correlation", origin.correlationId())
                .param("traceparent", origin.traceparent())
                .param("lifetime", command.instructionLifetime() == null ? null : Math.toIntExact(command.instructionLifetime().toMillis()), Types.INTEGER)
                .update();
        logTransition(id, null, PaymentState.RECEIVED, "submitted");
    }

    /**
     * Moves a payment from {@code from} to {@code to}, but only if it is still in {@code from}.
     * The conditional update makes a concurrent or repeated transition a no-op that the caller
     * can detect, instead of a silent overwrite.
     *
     * <p>{@code nextCheck} is when the resolver should look at the payment if nothing else happens;
     * null keeps the current time. It is cleared once the payment no longer waits on another bank.
     */
    boolean transition(UUID id, PaymentState from, PaymentState to, String cause,
                       JournalEntryId entry, String rejectionReason, Instant nextCheck) {
        return transition(id, from, to, cause, entry, rejectionReason, nextCheck, null);
    }

    /** Moves a payment to CLEARED and into the settlement cycle it cleared in. */
    boolean clear(UUID id, PaymentState from, String cause, JournalEntryId entry, ClearingCycles.Clearing clearing) {
        return transition(id, from, PaymentState.CLEARED, cause, entry, null, null, clearing);
    }

    private boolean transition(UUID id, PaymentState from, PaymentState to, String cause, JournalEntryId entry,
                               String rejectionReason, Instant nextCheck, ClearingCycles.Clearing clearing) {
        if (!from.canTransitionTo(to)) {
            throw new IllegalStateException("Illegal payment transition " + from + " -> " + to);
        }
        int updated = jdbc.sql("""
                        UPDATE payment
                           SET state = :to,
                               journal_entry_id = coalesce(:entry, journal_entry_id),
                               rejection_reason = coalesce(:reason, rejection_reason),
                               next_check_at = CASE WHEN :inFlight THEN coalesce(:nextCheck, next_check_at) END,
                               cleared_at = coalesce(:clearedAt, cleared_at),
                               settlement_cycle_id = coalesce(:cycle, settlement_cycle_id),
                               updated_at = now()
                         WHERE id = :id AND state = :from
                        """)
                .param("to", to.name())
                .param("entry", entry == null ? null : entry.value())
                .param("reason", rejectionReason)
                .param("inFlight", to.isInFlight())
                .param("nextCheck", nextCheck == null ? null : Timestamp.from(nextCheck), Types.TIMESTAMP)
                .param("clearedAt", clearing == null ? null : Timestamp.from(clearing.clearedAt()), Types.TIMESTAMP)
                .param("cycle", clearing == null ? null : clearing.cycleId(), Types.BIGINT)
                .param("id", id)
                .param("from", from.name())
                .update();
        if (updated == 1) {
            logTransition(id, from, to, cause);
        }
        return updated == 1;
    }

    boolean transition(UUID id, PaymentState from, PaymentState to, String cause,
                       JournalEntryId entry, String rejectionReason) {
        return transition(id, from, to, cause, entry, rejectionReason, null);
    }

    /**
     * Locks up to {@code limit} payments to each bank that are due a check, skipping any that another
     * transaction holds. A bank that owes many answers does not keep out the payments to others.
     */
    List<Payment> lockDue(Instant now, int limit) {
        return jdbc.sql("""
                        SELECT waiting.* FROM participant bank CROSS JOIN LATERAL (
                            SELECT * FROM payment
                             WHERE next_check_at <= ? AND creditor_agent = bank.code
                             ORDER BY next_check_at
                             LIMIT ?
                               FOR UPDATE SKIP LOCKED) waiting
                        """)
                .params(Timestamp.from(now), limit)
                .query(PAYMENT)
                .list();
    }

    void scheduleEnquiry(UUID id, int enquiryCount, Instant nextCheck) {
        jdbc.sql("UPDATE payment SET enquiry_count = ?, next_check_at = ? WHERE id = ?")
                .params(enquiryCount, Timestamp.from(nextCheck), id)
                .update();
    }

    void checkNoLaterThan(UUID id, Instant latest) {
        jdbc.sql("UPDATE payment SET next_check_at = least(next_check_at, ?) WHERE id = ?")
                .params(Timestamp.from(latest), id)
                .update();
    }

    /** A payment still waiting on another bank, with when it is next checked. */
    record InFlight(Payment payment, Instant nextCheckAt) {}

    /** Payments created before {@code createdBefore} that still wait on another bank, oldest first. */
    List<InFlight> inFlight(Instant createdBefore, int limit) {
        return jdbc.sql("""
                        SELECT * FROM payment
                         WHERE next_check_at IS NOT NULL AND created_at <= ?
                         ORDER BY created_at
                         LIMIT ?
                        """)
                .params(Timestamp.from(createdBefore), limit)
                .query((rs, row) -> new InFlight(PAYMENT.mapRow(rs, row), rs.getTimestamp("next_check_at").toInstant()))
                .list();
    }

    Optional<Payment> find(UUID id) {
        return jdbc.sql("""
                        SELECT id, state, payer_account_id, payee_account_id, creditor_agent, creditor_account,
                               creditor_name, amount, currency, reference, rejection_reason, journal_entry_id,
                               created_at, enquiry_count, correlation_id, instruction_lifetime_ms
                          FROM payment WHERE id = ?
                        """)
                .param(id)
                .query(PAYMENT)
                .optional();
    }

    Map<UUID, PaymentState> states(Collection<UUID> ids) {
        return jdbc.sql("SELECT id, state FROM payment WHERE id = ANY(?)").param(ids.toArray(UUID[]::new))
                .query((rs, row) -> Map.entry(rs.getObject("id", UUID.class), PaymentState.valueOf(rs.getString("state"))))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    /** Reads the payment and locks its row until the transaction ends. */
    Optional<Payment> lock(UUID id) {
        return jdbc.sql("""
                        SELECT id, state, payer_account_id, payee_account_id, creditor_agent, creditor_account,
                               creditor_name, amount, currency, reference, rejection_reason, journal_entry_id,
                               created_at, enquiry_count, correlation_id, instruction_lifetime_ms
                          FROM payment WHERE id = ? FOR UPDATE
                        """)
                .param(id)
                .query(PAYMENT)
                .optional();
    }

    void insertReversal(UUID paymentId, JournalEntryId original, JournalEntryId reversing, String reason) {
        jdbc.sql("""
                        INSERT INTO reversal (payment_id, original_entry_id, reversing_entry_id, reason)
                        VALUES (?, ?, ?, ?)
                        """)
                .params(paymentId, original.value(), reversing.value(), reason)
                .update();
    }

    private void logTransition(UUID id, PaymentState from, PaymentState to, String cause) {
        jdbc.sql("INSERT INTO payment_transition (payment_id, from_state, to_state, cause) VALUES (?, ?, ?, ?)")
                .params(id, from == null ? null : from.name(), to.name(), cause)
                .update();
        metrics.moved(from, to);
    }

    boolean hasMoneyInTransit(AccountId payer) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM payment WHERE payer_account_id = ? AND state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN'))")
                .param(payer.value()).query(Boolean.class).single();
    }

    long countSince(AccountId payer, Instant since) {
        return jdbc.sql("SELECT count(*) FROM payment WHERE payer_account_id = ? AND created_at > ?")
                .params(payer.value(), Timestamp.from(since)).query(Long.class).single();
    }
}
