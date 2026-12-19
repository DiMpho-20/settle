package dev.settle.core.paymentswitch;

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

    public enum Outcome { APPLIED, IGNORED, UNMATCHED }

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
                       UUID paymentId, Outcome outcome, String detail) {
        jdbc.sql("""
                        INSERT INTO inbound_message (message_id, participant_code, message_type, payload,
                                                     payment_id, outcome, detail)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(messageId, participantCode, messageType, payload, paymentId, outcome.name(), detail)
                .update();
    }
}
