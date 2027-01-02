package dev.settle.core.observability;

import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Counts the work that is waiting, for the metrics and for the overview of the console. */
@Component
public class Backlogs {

    private final JdbcClient jdbc;

    Backlogs(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Backlog read() {
        // next_check_at is set exactly while a payment waits on another bank, and is indexed.
        Map<String, Long> inFlight = jdbc.sql("""
                        SELECT state, count(*) AS payments FROM payment WHERE next_check_at IS NOT NULL GROUP BY state
                        """)
                .query((rs, row) -> Map.entry(rs.getString("state"), rs.getLong("payments"))).list().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        return jdbc.sql("""
                        SELECT (SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
                                  FROM payment WHERE next_check_at IS NOT NULL) AS oldest,
                               (SELECT count(*) FROM outbox_event WHERE status = 'PENDING') AS pending,
                               (SELECT coalesce(extract(epoch FROM now() - min(created_at)), 0)
                                  FROM outbox_event WHERE status = 'PENDING') AS lag,
                               (SELECT count(*) FROM outbox_event e JOIN payment p ON p.id = e.payment_id
                                 WHERE e.status = 'DEAD' AND p.next_check_at IS NOT NULL) AS dead,
                               (SELECT count(*) FROM inbound_message m WHERE m.outcome = 'CONFLICT'
                                   AND NOT EXISTS (SELECT 1 FROM operator_action a WHERE a.inbound_message_id = m.id)) AS conflicts,
                               (SELECT count(*) FROM reconciliation_item i WHERE i.result <> 'MATCHED'
                                   AND NOT EXISTS (SELECT 1 FROM reconciliation_resolution r WHERE r.item_id = i.id)) AS exceptions,
                               (SELECT count(*) FROM refused_statement r
                                 WHERE NOT EXISTS (SELECT 1 FROM participant_statement s
                                                    WHERE s.cycle_id = r.cycle_id AND s.participant_code = r.participant_code)) AS refused,
                               (SELECT count(*) FROM settlement_cycle c WHERE c.status = 'OPEN' AND c.closed_at IS NOT NULL) AS unconfirmed
                        """)
                .query((rs, row) -> new Backlog(inFlight, Math.max(0, rs.getDouble("oldest")), rs.getLong("pending"),
                        Math.max(0, rs.getDouble("lag")), rs.getLong("dead"), rs.getLong("conflicts"), rs.getLong("exceptions"),
                        rs.getLong("refused"), rs.getLong("unconfirmed")))
                .single();
    }
}
