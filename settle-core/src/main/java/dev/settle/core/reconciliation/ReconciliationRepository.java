package dev.settle.core.reconciliation;

import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.reconciliation.StatementMatcher.Finding;
import dev.settle.core.reconciliation.StatementMatcher.Known;
import dev.settle.core.reconciliation.StatementMatcher.Line;
import dev.settle.core.reconciliation.StatementMatcher.Rule;
import dev.settle.core.reconciliation.StatementMatcher.Waiting;
import dev.settle.core.settlement.SettlementCycle;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Statements, what became of their lines, and the exception queue. Reads payments of both directions, never writes them. */
@Repository
class ReconciliationRepository {

    /** A settled cycle that a bank has not accounted for yet. */
    record Outstanding(long cycleId, String participantCode) {}

    private static final RowMapper<ReconciliationException> EXCEPTION = (rs, row) -> new ReconciliationException(
            rs.getLong("id"), rs.getString("result"), rs.getString("reason"), rs.getString("participant_code"),
            rs.getLong("cycle_id"), rs.getString("currency"), rs.getObject("payment_id", UUID.class),
            rs.getObject("incoming_payment_id", UUID.class), rs.getString("state"),
            rs.getObject("payment_amount", Long.class), rs.getString("entry_reference"),
            rs.getObject("line_amount", Long.class),
            rs.getTimestamp("booked_at") == null ? null : rs.getTimestamp("booked_at").toInstant(),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("resolved_at") == null ? null : new ReconciliationException.Resolution(
                    rs.getString("operator"), rs.getString("resolution"), rs.getTimestamp("resolved_at").toInstant()));

    private static final String SELECT_EXCEPTIONS = """
            SELECT i.*, s.participant_code, s.cycle_id, c.currency, coalesce(p.state, n.state) AS state,
                   coalesce(p.amount, n.amount) AS payment_amount,
                   l.entry_reference, l.amount AS line_amount, l.booked_at,
                   r.operator, r.reason AS resolution, r.resolved_at
              FROM reconciliation_item i
              JOIN participant_statement s ON s.id = i.statement_id
              JOIN settlement_cycle c ON c.id = s.cycle_id
              LEFT JOIN statement_line l ON l.id = i.statement_line_id
              LEFT JOIN payment p ON p.id = i.payment_id
              LEFT JOIN incoming_payment n ON n.id = i.incoming_payment_id
              LEFT JOIN reconciliation_resolution r ON r.item_id = i.id
             WHERE i.result <> 'MATCHED'
            """;

    private final JdbcClient jdbc;

    ReconciliationRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * What to ask for now. For each bank and currency: the oldest settled cycle it has not answered
     * for, and every statement it sent that was refused, once its pause is over. The pause doubles
     * with each refusal, from 10 seconds to 10 minutes. Banks that joined after a cycle closed owe no
     * statement for it, and one that has lost its books cannot give any.
     *
     * <p>Refused statements are left out of the first group, so that later ones do not wait for them.
     */
    List<Outstanding> outstanding() {
        return jdbc.sql("""
                        WITH owed AS (
                            SELECT c.id, p.code, c.currency, c.closes_at, r.times, r.last_refused_at, r.kind
                              FROM settlement_cycle c
                              JOIN participant p ON p.created_at < c.closes_at
                              LEFT JOIN refused_statement r ON r.cycle_id = c.id AND r.participant_code = p.code
                             WHERE c.status = 'SETTLED'
                               AND NOT EXISTS (SELECT 1 FROM participant_statement s
                                                WHERE s.cycle_id = c.id AND s.participant_code = p.code)),
                        due AS (
                            (SELECT DISTINCT ON (code, currency) id, code, currency, closes_at
                               FROM owed WHERE times IS NULL
                              ORDER BY code, currency, closes_at)
                            UNION ALL
                            SELECT id, code, currency, closes_at FROM owed
                             WHERE kind <> 'LOST' AND last_refused_at <= now() - least(600, 10 * 2 ^ least(times - 1, 10)) * interval '1 second')
                        SELECT id, code FROM due ORDER BY code, currency, closes_at
                        """)
                .query((rs, row) -> new Outstanding(rs.getLong("id"), rs.getString("code"))).list();
    }

    /** Earlier cycles of the same currency whose statement from this bank was refused, oldest first. */
    List<Long> refusedBefore(SettlementCycle cycle, String participantCode) {
        return jdbc.sql("""
                        SELECT c.id FROM refused_statement r JOIN settlement_cycle c ON c.id = r.cycle_id
                         WHERE r.participant_code = :bank AND c.currency = :currency AND c.closes_at <= :opens
                           AND NOT EXISTS (SELECT 1 FROM participant_statement s
                                            WHERE s.cycle_id = c.id AND s.participant_code = r.participant_code)
                         ORDER BY c.closes_at
                        """)
                .param("bank", participantCode).param("currency", cycle.currency().getCurrencyCode())
                .param("opens", Timestamp.from(cycle.opensAt())).query(Long.class).list();
    }

    boolean hasStatement(long cycleId, String participantCode) {
        return jdbc.sql("SELECT count(*) FROM participant_statement WHERE cycle_id = ? AND participant_code = ?")
                .params(cycleId, participantCode).query(Long.class).single() > 0;
    }

    boolean isStatementIdUsed(String statementId, String participantCode) {
        return jdbc.sql("SELECT count(*) FROM participant_statement WHERE statement_id = ? AND participant_code = ?")
                .params(statementId, participantCode).query(Long.class).single() > 0;
    }

    /** @param answer null if it was too large to read */
    void recordRefusal(long cycleId, String participantCode, RefusedStatement.Kind kind, String reason, String answer) {
        jdbc.sql("""
                        INSERT INTO refused_statement (cycle_id, participant_code, kind, reason, answer_start, answer_length)
                        VALUES (:cycle, :bank, :kind, :reason, :start, :length)
                        ON CONFLICT (cycle_id, participant_code) DO UPDATE
                           SET kind = excluded.kind, reason = excluded.reason, answer_start = excluded.answer_start,
                               answer_length = excluded.answer_length, last_refused_at = now(),
                               times = refused_statement.times + 1
                        """)
                .param("cycle", cycleId).param("bank", participantCode).param("kind", kind.name())
                .param("reason", start(reason, 500))
                .param("start", answer == null ? null : start(answer, 1_000), Types.VARCHAR)
                .param("length", answer == null ? null : answer.length(), Types.INTEGER)
                .update();
    }

    /** At most {@code length} characters, never half of a pair, and without NUL, which PostgreSQL cannot store. */
    private static String start(String text, int length) {
        String start = text;
        if (text.length() > length) {
            start = text.substring(0, Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length);
        }
        return start.replace('\0', '\uFFFD');
    }

    List<RefusedStatement> refused(boolean openOnly, int limit) {
        return jdbc.sql("""
                        SELECT r.*, c.currency, c.business_date, s.received_at,
                               (SELECT count(*) FROM settlement_cycle later
                                 WHERE s.id IS NULL AND later.status = 'SETTLED' AND later.currency = c.currency
                                   AND later.closes_at > c.closes_at
                                   AND NOT EXISTS (SELECT 1 FROM participant_statement l
                                                    WHERE l.cycle_id = later.id AND l.participant_code = r.participant_code)
                               )::int AS later_waiting
                          FROM refused_statement r
                          JOIN settlement_cycle c ON c.id = r.cycle_id
                          LEFT JOIN participant_statement s ON s.cycle_id = r.cycle_id AND s.participant_code = r.participant_code
                         WHERE s.id IS NULL OR NOT :openOnly
                         ORDER BY r.last_refused_at DESC, r.cycle_id DESC LIMIT :limit
                        """)
                .param("openOnly", openOnly).param("limit", limit)
                .query((rs, row) -> new RefusedStatement(rs.getString("participant_code"), rs.getLong("cycle_id"),
                        rs.getString("currency"), rs.getObject("business_date", LocalDate.class),
                        RefusedStatement.Kind.valueOf(rs.getString("kind")), rs.getString("reason"),
                        rs.getString("answer_start"), rs.getObject("answer_length", Integer.class),
                        rs.getTimestamp("first_refused_at").toInstant(), rs.getTimestamp("last_refused_at").toInstant(),
                        rs.getInt("times"), rs.getInt("later_waiting"),
                        rs.getTimestamp("received_at") == null ? null : rs.getTimestamp("received_at").toInstant()))
                .list();
    }

    long insertStatement(String statementId, String participantCode, long cycleId, StatementReader.Lines lines, String payload) {
        return jdbc.sql("""
                        INSERT INTO participant_statement (statement_id, participant_code, cycle_id, entry_count, total_amount, payload)
                        VALUES (?, ?, ?, ?, ?, ?) RETURNING id
                        """)
                .params(statementId, participantCode, cycleId, lines.entries().size(), lines.total(), payload)
                .query(Long.class).single();
    }

    /** Stores the lines in the bank's order, in one statement because a cycle can have thousands. */
    List<Line> insertLines(long statement, List<StatementReader.Entry> entries) {
        return jdbc.sql("""
                        INSERT INTO statement_line (statement_id, line_number, entry_reference, original_message_id,
                                                    end_to_end_id, amount, creditor_account, booked_at, direction)
                        SELECT :statement, line.* FROM unnest(:numbers, :references, :messages, :endToEnds, :amounts,
                                                              :accounts, :bookings, :directions) AS line
                        RETURNING id, original_message_id, end_to_end_id, amount, creditor_account, direction = 'DBIT' AS incoming
                        """)
                .param("statement", statement)
                .param("numbers", IntStream.rangeClosed(1, entries.size()).boxed().toArray(Integer[]::new))
                .param("references", texts(entries, e -> e.source().entryReference()))
                .param("messages", texts(entries, e -> e.source().originalMessageId()))
                .param("endToEnds", texts(entries, e -> e.source().originalEndToEndId()))
                .param("amounts", entries.stream().map(StatementReader.Entry::minorUnits).toArray(Long[]::new))
                .param("accounts", texts(entries, e -> e.source().creditorAccount()))
                .param("bookings", entries.stream().map(e -> Timestamp.from(e.source().bookingDateTime())).toArray(Timestamp[]::new))
                .param("directions", texts(entries, e -> e.source().creditDebitIndicator()))
                .query((rs, row) -> new Line(rs.getLong("id"), rs.getString("original_message_id"),
                        rs.getString("end_to_end_id"), rs.getLong("amount"), rs.getString("creditor_account"),
                        rs.getBoolean("incoming")))
                .list();
    }

    /** The bank's payments of both directions that are in the cycle or that one of the lines names. */
    List<Known> known(SettlementCycle cycle, String participantCode, List<Line> lines) {
        return Stream.concat(
                sent(cycle, participantCode, lines.stream().filter(line -> !line.incoming()).toList()).stream(),
                received(cycle, participantCode, lines.stream().filter(Line::incoming).toList()).stream()).toList();
    }

    /** A rejected payment comes before one that was credited with the same reference, which then counts. */
    private List<Known> received(SettlementCycle cycle, String participantCode, List<Line> lines) {
        return jdbc.sql("""
                        SELECT p.id, p.message_id, p.end_to_end_id, p.amount, p.creditor_account, p.state, p.settlement_cycle_id,
                               EXISTS (SELECT 1 FROM reconciliation_item r
                                        WHERE r.incoming_payment_id = p.id AND r.statement_line_id IS NOT NULL) AS listed
                          FROM incoming_payment p
                         WHERE p.participant_code = :bank AND p.currency = :currency
                           AND p.id IN (SELECT id FROM incoming_payment WHERE settlement_cycle_id = :cycle
                                        UNION SELECT id FROM incoming_payment
                                               WHERE participant_code = :bank AND message_id = ANY(:messages)
                                        UNION SELECT id FROM incoming_payment
                                               WHERE participant_code = :bank AND end_to_end_id = ANY(:endToEnds))
                         ORDER BY p.state = 'REJECTED' DESC, p.received_at, p.id
                        """)
                .param("bank", participantCode)
                .param("currency", cycle.currency().getCurrencyCode())
                .param("cycle", cycle.id())
                .param("messages", texts(lines, Line::messageId))
                .param("endToEnds", texts(lines, Line::endToEndId))
                .query((rs, row) -> new Known(rs.getObject("id", UUID.class), rs.getString("message_id"), rs.getLong("amount"),
                        rs.getString("creditor_account"), rs.getString("state"), rs.getObject("settlement_cycle_id", Long.class),
                        rs.getBoolean("listed"), null, rs.getString("end_to_end_id"), true))
                .list();
    }

    private List<Known> sent(SettlementCycle cycle, String participantCode, List<Line> lines) {
        return jdbc.sql("""
                        SELECT p.id, i.message_id, p.amount, p.creditor_account, p.state, p.settlement_cycle_id,
                               EXISTS (SELECT 1 FROM reconciliation_item r
                                        WHERE r.payment_id = p.id AND r.statement_line_id IS NOT NULL) AS listed,
                               w.statement_line_id AS waiting_line, w.rule AS waiting_rule
                          FROM payment p
                          LEFT JOIN payment_instruction i ON i.payment_id = p.id
                          LEFT JOIN reconciliation_item w ON w.payment_id = p.id AND w.result = 'NOT_CLEARED_HERE'
                               AND NOT EXISTS (SELECT 1 FROM reconciliation_item m
                                                WHERE m.payment_id = p.id AND m.result = 'MATCHED')
                         WHERE p.creditor_agent = :bank AND p.currency = :currency
                           AND p.id IN (SELECT id FROM payment WHERE settlement_cycle_id = :cycle
                                        UNION SELECT unnest(:endToEnds)
                                        UNION SELECT payment_id FROM payment_instruction WHERE message_id = ANY(:messages))
                        """)
                .param("bank", participantCode)
                .param("currency", cycle.currency().getCurrencyCode())
                .param("cycle", cycle.id())
                .param("messages", uuids(lines, Line::messageId))
                .param("endToEnds", uuids(lines, Line::endToEndId))
                .query((rs, row) -> new Known(rs.getObject("id", UUID.class), rs.getString("message_id"),
                        rs.getLong("amount"), rs.getString("creditor_account"), rs.getString("state"),
                        rs.getObject("settlement_cycle_id", Long.class), rs.getBoolean("listed"),
                        rs.getObject("waiting_line") == null ? null
                                : new Waiting(rs.getLong("waiting_line"), Rule.valueOf(rs.getString("waiting_rule")))))
                .list();
    }

    void insertFindings(long statement, List<Finding> findings) {
        jdbc.sql("""
                        INSERT INTO reconciliation_item (statement_id, result, statement_line_id, payment_id, incoming_payment_id, rule, reason)
                        SELECT :statement, item.* FROM unnest(:results, :lines, :payments, :incoming, :rules, :reasons) AS item
                        """)
                .param("statement", statement)
                .param("results", texts(findings, f -> f.result().name()))
                .param("lines", findings.stream().map(Finding::lineId).toArray(Long[]::new))
                .param("payments", findings.stream().map(f -> f.incoming() ? null : f.paymentId()).toArray(UUID[]::new))
                .param("incoming", findings.stream().map(f -> f.incoming() ? f.paymentId() : null).toArray(UUID[]::new))
                .param("rules", texts(findings, f -> f.rule() == null ? null : f.rule().name()))
                .param("reasons", texts(findings, Finding::reason))
                .update();
    }

    /**
     * Closes exceptions that this statement's matches explain: the payment and its line had only
     * fallen on different sides of a cut-off. Returns how many.
     */
    int closeExplainedBy(long statement) {
        return jdbc.sql("""
                        INSERT INTO reconciliation_resolution (item_id, matched_item_id, reason)
                        SELECT e.id, m.id, 'matched later: ' || m.reason
                          FROM reconciliation_item m
                          JOIN LATERAL (
                               SELECT id FROM reconciliation_item WHERE payment_id = m.payment_id
                                  AND result IN ('NOT_CLEARED_HERE', 'MISSING_FROM_STATEMENT')
                               UNION ALL
                               SELECT id FROM reconciliation_item WHERE incoming_payment_id = m.incoming_payment_id
                                  AND result = 'MISSING_FROM_STATEMENT') e ON true
                         WHERE m.statement_id = ? AND m.result = 'MATCHED'
                           AND NOT EXISTS (SELECT 1 FROM reconciliation_resolution r WHERE r.item_id = e.id)
                        """)
                .param(statement).update();
    }

    List<ReconciliationException> exceptions(Long cycleId, boolean openOnly, int limit) {
        return jdbc.sql(SELECT_EXCEPTIONS + (openOnly ? " AND r.item_id IS NULL" : "")
                        + (cycleId == null ? "" : " AND s.cycle_id = :cycle") + " ORDER BY i.id DESC LIMIT :limit")
                .params(cycleId == null ? Map.of("limit", limit) : Map.of("limit", limit, "cycle", cycleId)).query(EXCEPTION).list();
    }

    Optional<ReconciliationException> exception(long id) {
        return jdbc.sql(SELECT_EXCEPTIONS + " AND i.id = ?").param(id).query(EXCEPTION).optional();
    }

    void resolve(long itemId, Justification by) {
        jdbc.sql("INSERT INTO reconciliation_resolution (item_id, operator, reason) VALUES (?, ?, ?)")
                .params(itemId, by.operator().trim(), by.reason().trim()).update();
    }

    /** By cycle, in one query. */
    Map<Long, List<StatementSummary>> statements(Collection<Long> cycleIds) {
        return jdbc.sql("""
                        SELECT s.cycle_id, s.participant_code, s.received_at, s.entry_count, s.total_amount,
                               count(i.id) FILTER (WHERE i.result = 'MATCHED')::int AS matched,
                               count(i.id) FILTER (WHERE i.result <> 'MATCHED')::int AS exceptions,
                               count(i.id) FILTER (WHERE i.result <> 'MATCHED' AND r.item_id IS NULL)::int AS open
                          FROM participant_statement s
                          LEFT JOIN reconciliation_item i ON i.statement_id = s.id
                          LEFT JOIN reconciliation_resolution r ON r.item_id = i.id
                         WHERE s.cycle_id = ANY(?)
                         GROUP BY s.id ORDER BY s.participant_code
                        """)
                .param(cycleIds.toArray(Long[]::new))
                .query((rs, row) -> Map.entry(rs.getLong("cycle_id"), new StatementSummary(rs.getString("participant_code"),
                        rs.getTimestamp("received_at").toInstant(), rs.getInt("entry_count"), rs.getLong("total_amount"),
                        rs.getInt("matched"), rs.getInt("exceptions"), rs.getInt("open"))))
                .list().stream().collect(Collectors.groupingBy(Map.Entry::getKey, Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    /** The ids that could be Settle's. Anything else a bank writes there cannot name a payment. */
    private static UUID[] uuids(List<Line> lines, Function<Line, String> id) {
        return lines.stream().map(id).filter(Objects::nonNull).flatMap(text -> {
            try {
                return Stream.of(UUID.fromString(text));
            } catch (IllegalArgumentException e) {
                return Stream.empty();
            }
        }).toArray(UUID[]::new);
    }

    private static <T> String[] texts(List<T> values, Function<T, String> text) {
        return values.stream().map(text).toArray(String[]::new);
    }
}
