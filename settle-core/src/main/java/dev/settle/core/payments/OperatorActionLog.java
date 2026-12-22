package dev.settle.core.payments;

import dev.settle.core.payments.OperatorAction.Justification;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Append-only record of manual actions, written in the transaction that performs them. */
@Repository
class OperatorActionLog {

    private static final RowMapper<OperatorAction> ACTION = (rs, row) -> new OperatorAction(
            OperatorAction.Type.valueOf(rs.getString("action")), rs.getObject("payment_id", UUID.class),
            rs.getString("message_id"), rs.getString("operator"), rs.getString("reason"),
            rs.getTimestamp("performed_at").toInstant());

    private final JdbcClient jdbc;

    OperatorActionLog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void record(OperatorAction.Type action, UUID paymentId, String messageId, Justification by) {
        jdbc.sql("INSERT INTO operator_action (action, payment_id, message_id, operator, reason) VALUES (?, ?, ?, ?, ?)")
                .params(action.name(), paymentId, messageId, by.operator().trim(), by.reason().trim())
                .update();
    }

    Optional<OperatorAction> reviewOf(String messageId) {
        return jdbc.sql("SELECT * FROM operator_action WHERE message_id = ?").param(messageId).query(ACTION).optional();
    }

    List<OperatorAction> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM operator_action WHERE payment_id = ? ORDER BY id").param(paymentId).query(ACTION).list();
    }
}
