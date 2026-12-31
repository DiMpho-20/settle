package dev.settle.core.paymentswitch;

import dev.settle.messages.TransactionStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Every message received from a participant, keyed by the participant and its message id (M2: an
 * inbound message is applied at most once). Append-only.
 */
@Component
public class InboundMessageLog {

    public enum Outcome {
        APPLIED,
        /** Nothing left to do: the payment's final outcome already agrees, or the report was only interim. */
        IGNORED,
        /** Nothing changed, because the report cannot be right as it is; a person must look. See {@link ConflictKind}. */
        CONFLICT,
        UNMATCHED
    }

    public enum ConflictKind {
        /** It contradicts the payment's final outcome. */
        OUTCOME,
        /** An earlier message from the same bank has its id and says something else. */
        REUSED_ID,
        /** Its message id and its payment reference belong to different payments. */
        TWO_PAYMENTS
    }

    /** @param id Settle's own number for the report; the bank's {@code messageId} can occur more than once */
    public record Conflict(long id, ConflictKind kind, String messageId, String participantCode, UUID paymentId, String reportedStatus,
                           String detail, Instant receivedAt) {}

    public record Entry(String messageId, String participantCode, UUID paymentId, String reportedStatus, Outcome outcome,
                        String payload) {}

    private static final String SELECT_CONFLICTS = """
            SELECT id, conflict_kind, message_id, participant_code, payment_id, reported_status, detail, received_at
              FROM inbound_message WHERE outcome = 'CONFLICT'
            """;

    private static final RowMapper<Conflict> CONFLICT = (rs, row) -> new Conflict(rs.getLong("id"),
            ConflictKind.valueOf(rs.getString("conflict_kind")), rs.getString("message_id"), rs.getString("participant_code"),
            rs.getObject("payment_id", UUID.class), rs.getString("reported_status"), rs.getString("detail"),
            rs.getTimestamp("received_at").toInstant());

    private final JdbcClient jdbc;

    public InboundMessageLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** The first message this bank sent with this id. */
    public Optional<Entry> find(String participantCode, String messageId) {
        return jdbc.sql("""
                        SELECT message_id, participant_code, payment_id, reported_status, outcome, payload FROM inbound_message
                         WHERE participant_code = ? AND message_id = ? AND conflict_kind IS DISTINCT FROM 'REUSED_ID'
                        """)
                .params(participantCode, messageId)
                .query((rs, row) -> new Entry(rs.getString("message_id"), rs.getString("participant_code"),
                        rs.getObject("payment_id", UUID.class), rs.getString("reported_status"),
                        Outcome.valueOf(rs.getString("outcome")), rs.getString("payload")))
                .optional();
    }

    /**
     * Records the message. Throws a duplicate-key exception if the bank's id was already recorded, or for
     * a {@link ConflictKind#REUSED_ID} if this content was. That rolls back whatever the same transaction
     * did on its behalf.
     *
     * @param conflict null unless {@code outcome} is CONFLICT, or UNMATCHED under an id that was used before
     */
    public void record(String messageId, String participantCode, String messageType, String payload,
                       UUID paymentId, TransactionStatus reported, Outcome outcome, ConflictKind conflict, String detail) {
        jdbc.sql("""
                        INSERT INTO inbound_message (message_id, participant_code, message_type, payload,
                                                     payment_id, reported_status, outcome, conflict_kind, detail)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """)
                .params(messageId, participantCode, messageType, payload, paymentId, reported.name(),
                        outcome.name(), conflict == null ? null : conflict.name(), detail)
                .update();
    }

    /** Whether any message about this payment was ever received from its bank. */
    public boolean anyAbout(UUID paymentId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM inbound_message WHERE payment_id = ?)")
                .param(paymentId).query(Boolean.class).single();
    }

    /** Reports that need a person to look at them, newest first. */
    public List<Conflict> conflicts(int limit) {
        return jdbc.sql(SELECT_CONFLICTS + " ORDER BY received_at DESC, id DESC LIMIT ?").param(limit).query(CONFLICT).list();
    }

    /** The conflicting reports with this message id, of any bank. */
    public List<Conflict> conflictsWithId(String messageId) {
        return jdbc.sql(SELECT_CONFLICTS + " AND message_id = ? ORDER BY id").param(messageId).query(CONFLICT).list();
    }
}
