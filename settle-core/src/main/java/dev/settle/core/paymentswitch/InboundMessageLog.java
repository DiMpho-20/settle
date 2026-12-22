package dev.settle.core.paymentswitch;

import dev.settle.messages.TransactionStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Every message received from a participant, keyed by its message id (M2: an inbound message
 * is applied at most once). Append-only.
 */
@Component
public class InboundMessageLog {

    public enum Outcome {
        APPLIED,
        /** Nothing left to do: the payment's final outcome already agrees, or the report was only interim. */
        IGNORED,
        /** The report contradicts the payment's final outcome. Nothing changed; a person must look. */
        CONFLICT,
        UNMATCHED
    }

    public record Conflict(String messageId, String participantCode, UUID paymentId, String reportedStatus,
                           String detail, Instant receivedAt) {}

    public record Entry(String messageId, String participantCode, UUID paymentId, Outcome outcome, String detail) {}

    private final JdbcClient jdbc;

    public InboundMessageLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Entry> find(String messageId) {
        return jdbc.sql("SELECT message_id, participant_code, payment_id, outcome, detail FROM inbound_message WHERE message_id = ?")
                .param(messageId)
                .query((rs, row) -> new Entry(rs.getString("message_id"), rs.getString("participant_code"),
                        rs.getObject("payment_id", UUID.class), Outcome.valueOf(rs.getString("outcome")),
                        rs.getString("detail")))
                .optional();
    }

    /**
     * Records the message. Throws a duplicate-key exception if the id was already recorded, which
     * rolls back whatever the same transaction did on its behalf.
     */
    public void record(String messageId, String participantCode, String messageType, String payload,
                       UUID paymentId, TransactionStatus reported, Outcome outcome, String detail) {
        jdbc.sql("""
                        INSERT INTO inbound_message (message_id, participant_code, message_type, payload,
                                                     payment_id, reported_status, outcome, detail)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(messageId, participantCode, messageType, payload, paymentId, reported.name(),
                        outcome.name(), detail)
                .update();
    }

    /** Whether any message about this payment was ever received from its bank. */
    public boolean anyAbout(UUID paymentId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM inbound_message WHERE payment_id = ?)")
                .param(paymentId).query(Boolean.class).single();
    }

    /** Reports that contradicted a final outcome, newest first. */
    public List<Conflict> conflicts(int limit) {
        return jdbc.sql("""
                        SELECT message_id, participant_code, payment_id, reported_status, detail, received_at
                          FROM inbound_message WHERE outcome = 'CONFLICT' ORDER BY received_at DESC LIMIT ?
                        """)
                .param(limit)
                .query((rs, row) -> new Conflict(rs.getString("message_id"), rs.getString("participant_code"),
                        rs.getObject("payment_id", UUID.class), rs.getString("reported_status"),
                        rs.getString("detail"), rs.getTimestamp("received_at").toInstant()))
                .list();
    }
}
