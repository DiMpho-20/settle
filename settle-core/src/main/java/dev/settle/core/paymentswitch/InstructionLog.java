package dev.settle.core.paymentswitch;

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
            rs.getString("participant_code"), rs.getString("payload"));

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
                        INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload)
                        VALUES (:message, :payment, :participant, :payload)
                        ON CONFLICT (payment_id) DO NOTHING
                        """)
                .param("message", instruction.messageId())
                .param("payment", instruction.paymentId())
                .param("participant", instruction.participantCode())
                .param("payload", instruction.payload())
                .update();
        return forPayment(instruction.paymentId()).orElseThrow();
    }

    public Optional<StoredInstruction> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT message_id, payment_id, participant_code, payload FROM payment_instruction WHERE payment_id = ?")
                .param(paymentId).query(INSTRUCTION).optional();
    }

    public Optional<StoredInstruction> byMessageId(UUID messageId) {
        return jdbc.sql("SELECT message_id, payment_id, participant_code, payload FROM payment_instruction WHERE message_id = ?")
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
                          FROM payment_attempt WHERE message_id = ? ORDER BY id
                        """)
                .param(messageId).query(ATTEMPT).list();
    }
}
