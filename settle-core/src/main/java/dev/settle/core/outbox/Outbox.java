package dev.settle.core.outbox;

import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Stores and hands out {@link OutboxEvent}s. Every method runs in the caller's transaction.
 *
 * <p>A result is recorded only for the claim that produced it. A relay that was slow enough to
 * lose its claim changes nothing when it finally answers.
 */
@Component
public class Outbox {

    private static final RowMapper<OutboxEvent> EVENT = (rs, row) -> new OutboxEvent(rs.getLong("id"),
            rs.getObject("payment_id", UUID.class), OutboxEvent.Status.valueOf(rs.getString("status")),
            rs.getInt("attempts"), rs.getInt("attempt_limit"), rs.getString("last_error"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("finished_at") == null ? null : rs.getTimestamp("finished_at").toInstant());

    private static final String DUE_FOR_EACH_BANK = """
            SELECT waiting.id FROM participant bank CROSS JOIN LATERAL (
                SELECT e.id FROM outbox_event e JOIN payment p ON p.id = e.payment_id
                 WHERE p.creditor_agent = bank.code AND e.status = 'PENDING' AND e.next_attempt_at <= :now
                 ORDER BY e.next_attempt_at
                 LIMIT :limit
                   FOR UPDATE OF e SKIP LOCKED) waiting
            """;

    private static final String DUE_FOR_PAYMENT = """
            SELECT id FROM outbox_event
             WHERE status = 'PENDING' AND next_attempt_at <= :now AND payment_id = :payment
             LIMIT :limit
               FOR UPDATE SKIP LOCKED
            """;

    private final JdbcClient jdbc;
    private final OutboxProperties properties;

    public Outbox(JdbcClient jdbc, OutboxProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** Adds the event that sends the payment's instruction. Call it where the payment is accepted. */
    public void append(UUID paymentId, Instant now) {
        jdbc.sql("""
                        INSERT INTO outbox_event (event_type, payment_id, attempt_limit, next_attempt_at)
                        VALUES ('SEND_INSTRUCTION', ?, ?, ?)
                        """)
                .params(paymentId, properties.maxAttempts(), Timestamp.from(now))
                .update();
    }

    /**
     * Claims due events, oldest due first, skipping any that another relay is claiming. The batch size
     * counts for each bank, so that a bank with many overdue events does not keep out those of others.
     */
    public List<OutboxEvent> claim(Instant now) {
        return claim(DUE_FOR_EACH_BANK, null, now, properties.batchSize());
    }

    /** Claims the payment's event if it is due. */
    public Optional<OutboxEvent> claimFor(UUID paymentId, Instant now) {
        return claim(DUE_FOR_PAYMENT, paymentId, now, 1).stream().findFirst();
    }

    private List<OutboxEvent> claim(String due, UUID onlyPayment, Instant now, int limit) {
        return jdbc.sql("WITH due AS MATERIALIZED (" + due + """
                        )
                        UPDATE outbox_event e
                           SET attempts = attempts + 1, next_attempt_at = :lease
                          FROM due
                         WHERE e.id = due.id
                        RETURNING e.*
                        """)
                .param("payment", onlyPayment, Types.OTHER)
                .param("now", Timestamp.from(now))
                .param("limit", limit)
                .param("lease", Timestamp.from(now.plus(properties.claimLease())))
                .query(EVENT)
                .list();
    }

    /** The receiver has the message. */
    public boolean delivered(OutboxEvent claimed, Instant now) {
        return finish(claimed, OutboxEvent.Status.DELIVERED, now, null);
    }

    /** Gives up. The event stays as a dead letter for an operator. */
    public boolean dead(OutboxEvent claimed, Instant now, String reason) {
        return finish(claimed, OutboxEvent.Status.DEAD, now, reason);
    }

    public boolean retryAt(OutboxEvent claimed, Instant next, String error) {
        return jdbc.sql("""
                        UPDATE outbox_event SET next_attempt_at = ?, last_error = ?
                         WHERE id = ? AND status = 'PENDING' AND attempts = ?
                        """)
                .params(Timestamp.from(next), abbreviate(error), claimed.id(), claimed.attempts())
                .update() == 1;
    }

    private boolean finish(OutboxEvent claimed, OutboxEvent.Status status, Instant now, String error) {
        return jdbc.sql("""
                        UPDATE outbox_event
                           SET status = ?, next_attempt_at = NULL, finished_at = ?, last_error = coalesce(?, last_error)
                         WHERE id = ? AND status = 'PENDING' AND attempts = ?
                        """)
                .params(status.name(), Timestamp.from(now), abbreviate(error), claimed.id(), claimed.attempts())
                .update() == 1;
    }

    /** Makes a dead letter due again with a fresh set of attempts. False if it is not dead. */
    public boolean revive(long eventId, Instant now) {
        return jdbc.sql("""
                        UPDATE outbox_event
                           SET status = 'PENDING', next_attempt_at = ?, finished_at = NULL, attempt_limit = attempts + ?
                         WHERE id = ? AND status = 'DEAD'
                        """)
                .params(Timestamp.from(now), properties.maxAttempts(), eventId)
                .update() == 1;
    }

    public Optional<OutboxEvent> find(long eventId) {
        return jdbc.sql("SELECT * FROM outbox_event WHERE id = ?").param(eventId).query(EVENT).optional();
    }

    public Optional<OutboxEvent> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM outbox_event WHERE payment_id = ?").param(paymentId).query(EVENT).optional();
    }

    /** Dead letters, newest first. */
    public List<OutboxEvent> deadLetters(int limit) {
        return jdbc.sql("SELECT * FROM outbox_event WHERE status = 'DEAD' ORDER BY finished_at DESC, id DESC LIMIT ?")
                .param(limit).query(EVENT).list();
    }

    private static String abbreviate(String text) {
        return text == null || text.length() <= 500 ? text : text.substring(0, 500);
    }
}
