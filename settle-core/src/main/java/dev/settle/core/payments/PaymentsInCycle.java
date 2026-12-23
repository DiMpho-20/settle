package dev.settle.core.payments;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** What settlement needs to know about, and do to, the payments of one cycle. */
@Repository
public class PaymentsInCycle {

    /** Cleared payments to one bank: how many, and how much the home institution owes for them. */
    public record Owed(String bankCode, int payments, long minorUnits) {}

    private final JdbcClient jdbc;

    PaymentsInCycle(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Per bank, in code order. Banks without cleared payments are left out. */
    public List<Owed> owed(long cycleId) {
        return jdbc.sql("""
                        SELECT creditor_agent, count(*)::int AS payments, sum(amount)::bigint AS total
                          FROM payment
                         WHERE settlement_cycle_id = ? AND state = 'CLEARED'
                         GROUP BY creditor_agent ORDER BY creditor_agent
                        """)
                .param(cycleId)
                .query((rs, row) -> new Owed(rs.getString("creditor_agent"), rs.getInt("payments"), rs.getLong("total")))
                .list();
    }

    /** Moves every cleared payment of the cycle to SETTLED and logs each move. Returns how many. */
    public int markSettled(long cycleId) {
        return jdbc.sql("""
                        WITH settled AS (
                            UPDATE payment SET state = 'SETTLED', updated_at = now()
                             WHERE settlement_cycle_id = :cycle AND state = 'CLEARED'
                            RETURNING id)
                        INSERT INTO payment_transition (payment_id, from_state, to_state, cause)
                        SELECT id, 'CLEARED', 'SETTLED', 'settlement cycle ' || :cycle FROM settled
                        """)
                .param("cycle", cycleId)
                .update();
    }
}
