package dev.settle.core.paymentswitch;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Outgoing instructions and every attempt to deliver them. Both tables are append-only. */
@Component
public class InstructionLog {

    private static final RowMapper<StoredInstruction> INSTRUCTION = (rs, row) -> new StoredInstruction(
            rs.getObject("message_id", UUID.class), rs.getObject("payment_id", UUID.class),
            rs.getString("participant_code"), rs.getString("payload"),
            rs.getTimestamp("expires_at") == null ? null : rs.getTimestamp("expires_at").toInstant());

    private static final RowMapper<DeliveryResult> ATTEMPT = (rs, row) -> new DeliveryResult(
            rs.getObject("message_id", UUID.class), DeliveryResult.Outcome.valueOf(rs.getString("outcome")),
            rs.getObject("http_status", Integer.class), rs.getLong("duration_ms"), rs.getString("detail"));

    private final JdbcClient jdbc;

    public InstructionLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Stores the instruction unless the payment already has one, and returns whichever is stored.
     * One instruction per payment (unique payment_id) is what keeps the message id stable when
     * routing runs twice.
     */
    public StoredInstruction storeOnce(StoredInstruction instruction) {
        jdbc.sql("""
                        INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload, expires_at)
                        VALUES (:message, :payment, :participant, :payload, :expires)
                        ON CONFLICT (payment_id) DO NOTHING
                        """)
                .param("message", instruction.messageId())
                .param("payment", instruction.paymentId())
                .param("participant", instruction.participantCode())
                .param("payload", instruction.payload())
                .param("expires", instruction.expiresAt() == null ? null : Timestamp.from(instruction.expiresAt()))
                .update();
        return forPayment(instruction.paymentId()).orElseThrow();
    }

    public Optional<StoredInstruction> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM payment_instruction WHERE payment_id = ?")
                .param(paymentId).query(INSTRUCTION).optional();
    }

    public Optional<StoredInstruction> byMessageId(UUID messageId) {
        return jdbc.sql("SELECT * FROM payment_instruction WHERE message_id = ?")
                .param(messageId).query(INSTRUCTION).optional();
    }

    public void recordAttempt(DeliveryResult result) {
        jdbc.sql("""
                        INSERT INTO payment_attempt (message_id, outcome, http_status, duration_ms, detail)
                        VALUES (?, ?, ?, ?, ?)
                        """)
                .params(result.messageId(), result.outcome().name(), result.httpStatus(),
                        Math.toIntExact(Math.min(result.durationMs(), Integer.MAX_VALUE)), result.detail())
                .update();
    }

    public List<DeliveryResult> attempts(UUID messageId) {
        return jdbc.sql("""
                        SELECT message_id, outcome, http_status, duration_ms, detail
                          FROM payment_attempt WHERE message_id = ? AND kind = 'INSTRUCTION' ORDER BY id
                        """)
                .param(messageId).query(ATTEMPT).list();
    }

    /** Records the enquiry with the time it was asked, which is what makes "not received" evidence. */
    public void recordEnquiry(EnquiryResult result, Instant askedAt) {
        jdbc.sql("""
                        INSERT INTO payment_attempt (message_id, kind, attempted_at, outcome, http_status, duration_ms, detail)
                        VALUES (?, 'ENQUIRY', ?, ?, ?, ?, ?)
                        """)
                .params(result.messageId(), Timestamp.from(askedAt), result.outcome().name(), result.httpStatus(),
                        Math.toIntExact(Math.min(result.durationMs(), Integer.MAX_VALUE)), result.detail())
                .update();
    }

    /** Outcomes of every status enquiry about the instruction, oldest first. */
    public List<EnquiryResult.Outcome> enquiries(UUID messageId) {
        return jdbc.sql("SELECT outcome FROM payment_attempt WHERE message_id = ? AND kind = 'ENQUIRY' ORDER BY id")
                .param(messageId).query((rs, row) -> EnquiryResult.Outcome.valueOf(rs.getString("outcome"))).list();
    }
}
