package dev.settle.core.payments;

import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.paymentswitch.InboundMessageLog;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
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

    void record(OperatorAction.Type action, UUID paymentId, Justification by) {
        record(action, paymentId, null, null, by);
    }

    void recordReview(InboundMessageLog.Conflict report, Justification by) {
        record(OperatorAction.Type.REVIEW_CONFLICT, report.paymentId(), report.messageId(), report.id(), by);
    }

    private void record(OperatorAction.Type action, UUID paymentId, String messageId, Long inboundId, Justification by) {
        jdbc.sql("INSERT INTO operator_action (action, payment_id, message_id, inbound_message_id, operator, reason) VALUES (?, ?, ?, ?, ?, ?)")
                .params(action.name(), paymentId, messageId, inboundId, by.operator().trim(), by.reason().trim())
                .update();
    }

    Optional<OperatorAction> reviewOf(InboundMessageLog.Conflict report) {
        return jdbc.sql("SELECT * FROM operator_action WHERE inbound_message_id = ?").param(report.id()).query(ACTION).optional();
    }

    /** By the number of the report. Those nobody has reviewed are left out. */
    Map<Long, OperatorAction> reviewsOf(List<InboundMessageLog.Conflict> reports) {
        return jdbc.sql("SELECT * FROM operator_action WHERE inbound_message_id = ANY(?)")
                .param(reports.stream().map(InboundMessageLog.Conflict::id).toArray(Long[]::new))
                .query((rs, row) -> Map.entry(rs.getLong("inbound_message_id"), ACTION.mapRow(rs, row)))
                .list().stream().collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    List<OperatorAction> forPayment(UUID paymentId) {
        return jdbc.sql("SELECT * FROM operator_action WHERE payment_id = ? ORDER BY id").param(paymentId).query(ACTION).list();
    }
}
