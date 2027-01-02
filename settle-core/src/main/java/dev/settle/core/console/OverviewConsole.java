package dev.settle.core.console;

import dev.settle.core.observability.Backlogs;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Reads what the overview and the page about the banks show. */
@Component
public class OverviewConsole {

    static final Duration LATELY = Duration.ofDays(1);
    static final int MAX_MESSAGES = 20;
    /** Messages have no index by bank. A bank that has been quiet for this many shows none, instead of a search through all. */
    private static final int LATEST_MESSAGES = 5_000;

    /** What is not settled belongs to a cycle that is not settled, and those are few, however many payments there were. */
    static final String OWED = """
            SELECT bank, currency, sum(amount)::bigint AS total FROM (
                SELECT p.creditor_agent AS bank, p.currency, p.amount
                  FROM settlement_cycle c JOIN payment p ON p.settlement_cycle_id = c.id WHERE c.status = 'OPEN' AND p.state = 'CLEARED'
                UNION ALL
                SELECT i.participant_code, i.currency, -i.amount
                  FROM settlement_cycle c JOIN incoming_payment i ON i.settlement_cycle_id = c.id WHERE c.status = 'OPEN' AND i.state = 'CREDITED') unsettled
             GROUP BY bank, currency ORDER BY currency
            """;

    private final JdbcClient jdbc;
    private final Backlogs backlogs;
    private final Clock clock;

    OverviewConsole(JdbcClient jdbc, Backlogs backlogs, Clock clock) {
        this.jdbc = jdbc;
        this.backlogs = backlogs;
        this.clock = clock;
    }

    public Overview overview() {
        Instant now = clock.instant();
        Timestamp since = Timestamp.from(now.minus(LATELY));
        return new Overview(now,
                counts("SELECT state, count(*) FROM payment WHERE created_at > ? GROUP BY state", since),
                counts("SELECT state, count(*) FROM incoming_payment WHERE received_at > ? GROUP BY state", since),
                jdbc.sql("SELECT count(*) FROM incoming_payment_return r JOIN payment p ON p.id = r.payment_id WHERE p.created_at > ?")
                        .param(since).query(Long.class).single(),
                jdbc.sql("SELECT currency, sum(amount)::bigint AS total FROM payment WHERE next_check_at IS NOT NULL GROUP BY currency ORDER BY currency")
                        .query((rs, row) -> amount(rs.getLong("total"), rs.getString("currency"))).list(),
                backlogs.read(),
                jdbc.sql("""
                                SELECT c.id, c.currency, c.closes_at,
                                       (SELECT count(*) FROM payment p WHERE p.settlement_cycle_id = c.id)
                                       + (SELECT count(*) FROM incoming_payment i WHERE i.settlement_cycle_id = c.id) AS payments
                                  FROM settlement_cycle c WHERE c.status = 'OPEN' AND c.closed_at IS NULL ORDER BY c.closes_at, c.currency
                                """)
                        .query((rs, row) -> new Overview.Cycle(rs.getLong("id"), rs.getString("currency"), rs.getTimestamp("closes_at").toInstant(),
                                rs.getLong("payments"))).list(),
                jdbc.sql("SELECT id, currency, settled_at FROM settlement_cycle WHERE status = 'SETTLED' ORDER BY id DESC LIMIT 1")
                        .query((rs, row) -> new Overview.Settled(rs.getLong("id"), rs.getString("currency"), rs.getTimestamp("settled_at").toInstant()))
                        .optional().orElse(null));
    }

    /** For every bank that had anything to do with Settle lately. */
    public Map<String, BankActivity> activity() {
        Timestamp since = Timestamp.from(clock.instant().minus(LATELY));
        Map<String, Map<String, Long>> outgoing = countsByBank("""
                SELECT creditor_agent AS bank, state, count(*) AS n FROM payment
                 WHERE creditor_agent IS NOT NULL AND created_at > ? GROUP BY 1, 2
                """, since);
        Map<String, Map<String, Long>> incoming = countsByBank("""
                SELECT participant_code AS bank, state, count(*) AS n FROM incoming_payment WHERE received_at > ? GROUP BY 1, 2
                """, since);
        Map<String, List<Desk.Amount>> owed = new HashMap<>();
        jdbc.sql(OWED)
                .query((rs, row) -> Map.entry(rs.getString("bank"), amount(rs.getLong("total"), rs.getString("currency")))).list()
                .forEach(each -> owed.merge(each.getKey(), List.of(each.getValue()),
                        (one, more) -> Stream.concat(one.stream(), more.stream()).toList()));
        Map<String, BankActivity> all = new HashMap<>();
        for (Map<String, ?> banks : List.of(outgoing, incoming, owed)) {
            banks.keySet().forEach(bank -> all.computeIfAbsent(bank, code -> new BankActivity(outgoing.getOrDefault(code, Map.of()),
                    incoming.getOrDefault(code, Map.of()), owed.getOrDefault(code, List.of()))));
        }
        return all;
    }

    /** The latest messages between Settle and a bank, newest first. */
    public List<BankMessage> messages(String bank) {
        return jdbc.sql("""
                        (SELECT a.attempted_at AS at, CASE a.kind WHEN 'ENQUIRY' THEN 'ENQUIRY' ELSE 'INSTRUCTION' END AS kind,
                                a.outcome AS what, a.duration_ms::bigint AS duration_ms, i.payment_id
                           FROM (SELECT * FROM payment_attempt ORDER BY id DESC LIMIT :latest) a
                           JOIN payment_instruction i ON i.message_id = a.message_id
                          WHERE i.participant_code = :bank ORDER BY a.id DESC LIMIT :limit)
                        UNION ALL
                        (SELECT m.received_at, 'REPORT', coalesce(m.reported_status, m.message_type), NULL, m.payment_id
                           FROM (SELECT * FROM inbound_message ORDER BY id DESC LIMIT :latest) m
                          WHERE m.participant_code = :bank ORDER BY m.id DESC LIMIT :limit)
                        UNION ALL
                        (SELECT p.received_at, 'PAYMENT', p.state, NULL, p.id
                           FROM (SELECT * FROM incoming_payment ORDER BY received_at DESC, id LIMIT :latest) p
                          WHERE p.participant_code = :bank ORDER BY p.received_at DESC LIMIT :limit)
                         ORDER BY at DESC LIMIT :limit
                        """)
                .param("bank", bank).param("latest", LATEST_MESSAGES).param("limit", MAX_MESSAGES)
                .query((rs, row) -> new BankMessage(rs.getTimestamp("at").toInstant(), BankMessage.Kind.valueOf(rs.getString("kind")),
                        rs.getString("what"), rs.getObject("duration_ms", Long.class), rs.getObject("payment_id", UUID.class))).list();
    }

    private Map<String, Long> counts(String sql, Timestamp since) {
        Map<String, Long> counts = new TreeMap<>();
        jdbc.sql(sql).param(since).query((rs, row) -> Map.entry(rs.getString(1), rs.getLong(2))).list()
                .forEach(each -> counts.put(each.getKey(), each.getValue()));
        return counts;
    }

    private Map<String, Map<String, Long>> countsByBank(String sql, Timestamp since) {
        Map<String, Map<String, Long>> counts = new HashMap<>();
        jdbc.sql(sql).param(since).query((rs, row) -> Map.entry(rs.getString("bank"), Map.entry(rs.getString("state"), rs.getLong("n")))).list()
                .forEach(each -> counts.computeIfAbsent(each.getKey(), bank -> new TreeMap<>()).put(each.getValue().getKey(), each.getValue().getValue()));
        return counts;
    }

    private static Desk.Amount amount(long minorUnits, String currency) {
        return new Desk.Amount(PaymentSummary.major(minorUnits, currency), currency);
    }
}
