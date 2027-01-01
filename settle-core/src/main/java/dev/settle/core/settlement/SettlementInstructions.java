package dev.settle.core.settlement;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** What Settle knows about its requests to the central bank, one for each cycle in which something cleared. */
@Repository
public class SettlementInstructions {

    public enum State { ASKING, REFUSED, CONFIRMED }

    /**
     * @param attempts how often it was asked without getting a confirmation
     * @param problem why it did not confirm last time; null if it was never asked or has confirmed since
     */
    public record Instruction(long cycleId, State state, int attempts, String problem, Instant askedAt, Instant nextAttemptAt, Instant confirmedAt) {}

    private final JdbcClient jdbc;

    SettlementInstructions(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void add(long cycleId, Instant now) {
        jdbc.sql("INSERT INTO settlement_instruction (cycle_id, asked_at, next_attempt_at) VALUES (?, ?, ?)")
                .params(cycleId, Timestamp.from(now), Timestamp.from(now)).update();
    }

    /** Another instance can have had its confirmation in the meantime. Then there is nothing to note. */
    void notConfirmed(long cycleId, boolean refused, String problem, Instant now, Duration pause) {
        jdbc.sql("""
                        UPDATE settlement_instruction
                           SET state = ?, attempts = attempts + 1, problem = ?, last_attempt_at = ?, next_attempt_at = ?
                         WHERE cycle_id = ? AND state <> 'CONFIRMED'
                        """)
                .params((refused ? State.REFUSED : State.ASKING).name(), problem, Timestamp.from(now), Timestamp.from(now.plus(pause)), cycleId).update();
    }

    void confirmed(long cycleId, Instant now) {
        jdbc.sql("UPDATE settlement_instruction SET state = 'CONFIRMED', problem = NULL, last_attempt_at = ?, confirmed_at = ? WHERE cycle_id = ?")
                .params(Timestamp.from(now), Timestamp.from(now), cycleId).update();
    }

    public Optional<Instruction> find(long cycleId) {
        return jdbc.sql("SELECT * FROM settlement_instruction WHERE cycle_id = ?").param(cycleId).query(SettlementInstructions::map).optional();
    }

    /** By cycle, in one query. Cycles without one are left out. */
    public Map<Long, Instruction> of(Collection<Long> cycleIds) {
        return jdbc.sql("SELECT * FROM settlement_instruction WHERE cycle_id = ANY(?)").param(cycleIds.toArray(Long[]::new))
                .query(SettlementInstructions::map).list().stream().collect(Collectors.toMap(Instruction::cycleId, i -> i));
    }

    private static Instruction map(ResultSet rs, int row) throws SQLException {
        Timestamp confirmed = rs.getTimestamp("confirmed_at");
        return new Instruction(rs.getLong("cycle_id"), State.valueOf(rs.getString("state")), rs.getInt("attempts"), rs.getString("problem"),
                rs.getTimestamp("asked_at").toInstant(), rs.getTimestamp("next_attempt_at").toInstant(), confirmed == null ? null : confirmed.toInstant());
    }
}
