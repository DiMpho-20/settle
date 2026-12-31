package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** What PostgreSQL refuses to do to a payment, for the application's own role and for the owner (P3). */
@IntegrationTest
class PaymentRowProtectionTest {

    @Autowired
    JdbcClient appJdbc;

    @ParameterizedTest
    @ValueSource(strings = {
        "amount = amount + 1", "currency = 'USD'", "payer_account_id = payee_account_id",
        "payee_account_id = payer_account_id", "reference = 'other'", "creditor_account = 'B-2'",
        "creditor_name = 'other'", "created_at = created_at - interval '1 day'", "correlation_id = 'other'",
        "traceparent = 'other'", "id = gen_random_uuid()"})
    void whatWasAskedForNeverChanges(String change) throws SQLException {
        for (String role : List.of("settle_app", "settle")) {
            withPayment("RECEIVED", (jdbc, id) -> {
                jdbc.sql("SET LOCAL ROLE " + role).update();
                assertRefused(jdbc, "UPDATE payment SET " + change + " WHERE id = ?", id, "cannot be changed");
            });
        }
    }

    /** The table in the database and the one in {@link PaymentState} are the same table. */
    @Test
    void theDatabaseAllowsExactlyTheTransitionsTheApplicationKnows() throws SQLException {
        for (PaymentState from : PaymentState.values()) {
            for (PaymentState to : PaymentState.values()) {
                if (from == to) {
                    continue;
                }
                withPayment(from.name(), (owner, id) -> {
                    boolean allowed = !refusedAsATransition(owner, id, to);
                    assertThat(allowed).as("%s to %s", from, to).isEqualTo(from.canTransitionTo(to));
                });
            }
        }
    }

    @Test
    void theEntryOfAPaymentChangesOnlyWithItsState() throws SQLException {
        withPayment("REVERSED", (owner, id) -> {
            long other = owner.sql("INSERT INTO journal_entry (entry_type, currency) VALUES ('X', 'ZAR') RETURNING id")
                    .query(Long.class).single();
            assertRefused(owner, "UPDATE payment SET journal_entry_id = " + other + " WHERE id = ?", id, "cannot be changed");
            assertRefused(owner, "UPDATE payment SET rejection_reason = 'other' WHERE id = ?", id, "cannot be changed");
        });
    }

    @Test
    void aPaymentIsNeverDeleted() throws SQLException {
        withPayment("REJECTED", (owner, id) -> assertRefused(owner, "DELETE FROM payment WHERE id = ?", id, "never deleted"));
        assertThatThrownBy(() -> appJdbc.sql("DELETE FROM payment WHERE id = ?").param(UUID.randomUUID()).update())
                .hasMessageContaining("permission denied");
    }

    /** The switch and the resolver plan the next check without moving the payment. */
    @Test
    void theNextCheckCanStillBePlanned() throws SQLException {
        withPayment("ROUTED", (owner, id) -> assertThat(owner.sql(
                "UPDATE payment SET next_check_at = now() + interval '1 hour', enquiry_count = enquiry_count + 1 WHERE id = ?")
                .param(id).update()).isEqualTo(1));
    }

    private interface Work {
        void on(JdbcClient jdbc, UUID payment);
    }

    /** Runs the work on a payment that was put in {@code state} with the triggers off, and rolls everything back. */
    private static void withPayment(String state, Work work) throws SQLException {
        try (Connection connection = PostgresTestcontainer.ownerConnection()) {
            JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
            UUID id = UUID.randomUUID();
            jdbc.sql("SET LOCAL session_replication_role = replica").update();
            boolean cleared = state.equals("CLEARED") || state.equals("SETTLED");
            Long cycle = !cleared ? null : jdbc.sql("""
                    INSERT INTO settlement_cycle (currency, business_date, opens_at, closes_at)
                    VALUES ('XTS', now()::date, now(), now() + interval '1 hour') RETURNING id
                    """).query(Long.class).single();
            jdbc.sql("""
                    INSERT INTO payment (id, state, payer_account_id, payee_account_id, amount, currency, next_check_at,
                                         journal_entry_id, cleared_at, settlement_cycle_id)
                    VALUES (:id, :state, :payer, :payee, 100, 'XTS',
                            CASE WHEN :state IN ('ACCEPTED', 'ROUTED', 'UNKNOWN') THEN now() END,
                            CASE WHEN :state = 'COMPLETED' THEN :entry END, CASE WHEN :cleared THEN now() END, :cycle)
                    """).param("id", id).param("state", state).param("payer", account(jdbc)).param("payee", account(jdbc))
                    .param("entry", entry(jdbc)).param("cleared", cleared).param("cycle", cycle, java.sql.Types.BIGINT).update();
            jdbc.sql("SET LOCAL session_replication_role = origin").update();
            try {
                work.on(jdbc, id);
            } finally {
                connection.rollback();
            }
        }
    }

    private static long account(JdbcClient jdbc) {
        return jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES (?, 'x', 'LIABILITY', 'XTS') RETURNING id")
                .param("ROW-" + UUID.randomUUID()).query(Long.class).single();
    }

    private static long entry(JdbcClient jdbc) {
        return jdbc.sql("INSERT INTO journal_entry (entry_type, currency) VALUES ('X', 'XTS') RETURNING id").query(Long.class).single();
    }

    /** Other rules, such as the one that a cleared payment has a cycle, may still refuse a legal transition here. */
    private static boolean refusedAsATransition(JdbcClient jdbc, UUID id, PaymentState to) {
        try {
            jdbc.sql("UPDATE payment SET state = ? WHERE id = ?").params(to.name(), id).update();
            return false;
        } catch (DataAccessException e) {
            return e.getMessage().contains("cannot move from");
        }
    }

    private static void assertRefused(JdbcClient jdbc, String sql, UUID id, String message) {
        jdbc.sql("SAVEPOINT s").update();
        assertThatThrownBy(() -> jdbc.sql(sql).param(id).update()).isInstanceOf(DataAccessException.class)
                .hasMessageContaining(message);
        jdbc.sql("ROLLBACK TO s").update();
    }
}
