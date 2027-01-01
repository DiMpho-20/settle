package dev.settle.core.incoming;

import dev.settle.core.incoming.IncomingInCycle.Received;
import dev.settle.core.incoming.IncomingPayment.State;
import dev.settle.core.payments.PaymentState;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Stores incoming payments with their history. The caller's transaction decides what commits together. */
@Repository
class IncomingPaymentRepository {

    /** @param payload the message as the bank first sent it */
    record Stored(IncomingPayment payment, String payload) {}

    private final JdbcClient jdbc;

    IncomingPaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Makes everything about one message of one bank take turns until the transaction ends, also when the
     * message is not stored yet and there is no row to lock.
     */
    void lockMessage(String participantCode, String messageId) {
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(hashtextextended(?, 0))")
                .param("incoming " + participantCode + " " + messageId).query(Integer.class).single();
    }

    Optional<Stored> find(String participantCode, String messageId) {
        return jdbc.sql("SELECT * FROM incoming_payment WHERE participant_code = ? AND message_id = ?")
                .params(participantCode, messageId)
                .query((rs, row) -> new Stored(map(rs), rs.getString("payload"))).optional();
    }

    Optional<IncomingPayment> find(UUID id) {
        return jdbc.sql("SELECT * FROM incoming_payment WHERE id = ?").param(id).query((rs, row) -> map(rs)).optional();
    }

    /** Makes returns of one payment take turns until the transaction ends. */
    void lock(UUID id) {
        jdbc.sql("SELECT 1 FROM incoming_payment WHERE id = ? FOR NO KEY UPDATE").param(id).query(Integer.class).single();
    }

    void insertReturn(UUID id, UUID paymentId, String operator, String reason) {
        jdbc.sql("INSERT INTO incoming_payment_return (incoming_payment_id, payment_id, operator, reason) VALUES (?, ?, ?, ?)")
                .params(id, paymentId, operator, reason).update();
    }

    List<ReturnIncoming.Return> returns(UUID id) {
        return jdbc.sql("""
                        SELECT r.*, p.state, p.rejection_reason FROM incoming_payment_return r JOIN payment p ON p.id = r.payment_id
                         WHERE r.incoming_payment_id = ? ORDER BY r.id
                        """)
                .param(id).query((rs, row) -> {
                    ReturnIncoming.State state = ReturnIncoming.State.of(PaymentState.valueOf(rs.getString("state")));
                    return new ReturnIncoming.Return(rs.getObject("payment_id", UUID.class), state,
                            state == ReturnIncoming.State.FAILED ? rs.getString("rejection_reason") : null, rs.getString("operator"),
                            rs.getString("reason"), rs.getTimestamp("requested_at").toInstant());
                }).list();
    }

    /** The message in which this reference was credited before. */
    Optional<String> creditedIn(String participantCode, String endToEndId) {
        return jdbc.sql("""
                        SELECT message_id FROM incoming_payment
                         WHERE participant_code = ? AND end_to_end_id = ? AND state <> 'REJECTED'
                        """)
                .params(participantCode, endToEndId).query(String.class).optional();
    }

    /** @param account null if the bank named none that exists */
    void insert(IncomingPayment p, Long account, String payload, String correlationId) {
        jdbc.sql("""
                        INSERT INTO incoming_payment (id, participant_code, message_id, end_to_end_id, state, creditor_account,
                                account_id, amount, currency, debtor_name, debtor_account, reference, expires_at, reason_code,
                                reason, report_id, decided_at, journal_entry_id, settlement_cycle_id, payload, correlation_id)
                        VALUES (:id, :bank, :message, :endToEnd, :state, :creditorAccount, :account, :amount, :currency,
                                :debtorName, :debtorAccount, :reference, :expires, :reasonCode, :reason, :report, :decided,
                                :entry, :cycle, :payload, :correlation)
                        """)
                .param("id", p.id()).param("bank", p.participantCode()).param("message", p.messageId())
                .param("endToEnd", p.endToEndId()).param("state", p.state().name())
                .param("creditorAccount", p.creditorAccount()).param("account", account, Types.BIGINT)
                .param("amount", p.minorUnits()).param("currency", p.currency())
                .param("debtorName", p.debtorName(), Types.VARCHAR).param("debtorAccount", p.debtorAccount(), Types.VARCHAR)
                .param("reference", p.reference(), Types.VARCHAR)
                .param("expires", p.expiresAt() == null ? null : Timestamp.from(p.expiresAt()), Types.TIMESTAMP)
                .param("reasonCode", p.reasonCode(), Types.VARCHAR).param("reason", p.reason(), Types.VARCHAR)
                .param("report", p.reportId()).param("decided", Timestamp.from(p.decidedAt()))
                .param("entry", p.journalEntryId(), Types.BIGINT).param("cycle", p.settlementCycleId(), Types.BIGINT)
                .param("payload", payload).param("correlation", correlationId, Types.VARCHAR)
                .update();
        jdbc.sql("INSERT INTO incoming_payment_event (incoming_payment_id, what, detail) VALUES (?, ?, ?)")
                .params(p.id(), p.state().name(), p.state() == State.REJECTED ? p.reasonCode() + ": " + p.reason()
                        : "credited to " + p.creditorAccount())
                .update();
    }

    /** Keeps other content that came under a used id, once however often it is sent. */
    void recordReuse(UUID id, String payload) {
        jdbc.sql("""
                        INSERT INTO incoming_payment_event (incoming_payment_id, what, detail, payload)
                        VALUES (?, 'REUSED_ID', 'other content under the same message id, refused', ?) ON CONFLICT DO NOTHING
                        """)
                .params(id, payload).update();
    }

    List<Received> received(long cycleId) {
        return jdbc.sql("""
                        SELECT participant_code, count(*)::int AS payments, sum(amount)::bigint AS total
                          FROM incoming_payment WHERE settlement_cycle_id = ?
                         GROUP BY participant_code ORDER BY participant_code
                        """)
                .param(cycleId)
                .query((rs, row) -> new Received(rs.getString("participant_code"), rs.getInt("payments"), rs.getLong("total")))
                .list();
    }

    int markSettled(long cycleId) {
        return jdbc.sql("""
                        WITH settled AS (
                            UPDATE incoming_payment SET state = 'SETTLED'
                             WHERE settlement_cycle_id = :cycle AND state = 'CREDITED'
                            RETURNING id)
                        INSERT INTO incoming_payment_event (incoming_payment_id, what, detail)
                        SELECT id, 'SETTLED', 'settlement cycle ' || :cycle FROM settled
                        """)
                .param("cycle", cycleId).update();
    }

    private static IncomingPayment map(ResultSet rs) throws SQLException {
        return new IncomingPayment(rs.getObject("id", UUID.class), rs.getString("participant_code"), rs.getString("message_id"),
                rs.getString("end_to_end_id"), State.valueOf(rs.getString("state")), rs.getString("creditor_account"),
                rs.getLong("amount"), rs.getString("currency"), rs.getString("debtor_name"), rs.getString("debtor_account"),
                rs.getString("reference"), rs.getTimestamp("expires_at") == null ? null : rs.getTimestamp("expires_at").toInstant(),
                rs.getString("reason_code"), rs.getString("reason"), rs.getString("report_id"),
                rs.getTimestamp("decided_at").toInstant(), rs.getObject("journal_entry_id", Long.class),
                rs.getObject("settlement_cycle_id", Long.class));
    }
}
