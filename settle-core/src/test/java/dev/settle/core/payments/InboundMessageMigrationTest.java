package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.PostgresTestcontainer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** V19 and V20 on a database that already has payments, reports and a reviewed conflict. */
class InboundMessageMigrationTest {

    static final String OLD_MESSAGES = """
            SELECT message_id, participant_code, message_type, payload, payment_id, outcome, detail, received_at, reported_status
              FROM inbound_message ORDER BY message_id""";
    static final String OLD_ACTIONS = """
            SELECT id, action, payment_id, message_id, operator, reason, performed_at FROM operator_action ORDER BY id""";

    @Test
    void reportsAndReviewsAreKeptAndBothTablesStayAppendOnly() {
        String name = "inbound_" + ProcessHandle.current().pid();
        PostgresTestcontainer.ownerJdbcClient().sql("CREATE DATABASE " + name).update();
        String url = PostgresTestcontainer.jdbcUrl(name);
        migrate(url, "18");
        JdbcClient jdbc = JdbcClient.create(new DriverManagerDataSource(url, "settle", "settle"));
        for (String bank : List.of("SIMA", "SIMB")) {
            jdbc.sql("INSERT INTO participant (code, name, base_url) VALUES (?, 'Bank', 'http://localhost:1')").param(bank).update();
        }
        UUID payment = reversedPayment(jdbc);
        for (String outcome : List.of("APPLIED", "IGNORED", "UNMATCHED", "CONFLICT", "CONFLICT-REVIEWED")) {
            jdbc.sql("""
                    INSERT INTO inbound_message (message_id, participant_code, message_type, payload, payment_id, outcome)
                    VALUES (?, 'SIMA', 'PaymentStatusReport', '{}', ?, ?)
                    """).params("R-" + outcome, outcome.equals("UNMATCHED") ? null : payment, outcome.replace("-REVIEWED", "")).update();
        }
        jdbc.sql("""
                INSERT INTO operator_action (action, payment_id, message_id, operator, reason)
                VALUES ('REVERSE', :id, NULL, 'thandi', 'x'), ('REVIEW_CONFLICT', :id, 'R-CONFLICT-REVIEWED', 'thandi', 'called')
                """).param("id", payment).update();
        List<Map<String, Object>> messages = jdbc.sql(OLD_MESSAGES).query().listOfRows();
        List<Map<String, Object>> actions = jdbc.sql(OLD_ACTIONS).query().listOfRows();

        migrate(url, "latest");

        assertThat(jdbc.sql(OLD_MESSAGES).query().listOfRows()).isEqualTo(messages);
        assertThat(jdbc.sql(OLD_ACTIONS).query().listOfRows()).isEqualTo(actions);
        assertThat(jdbc.sql("""
                SELECT m.message_id FROM inbound_message m
                 WHERE m.outcome = 'CONFLICT' AND m.conflict_kind = 'OUTCOME'
                   AND NOT EXISTS (SELECT 1 FROM operator_action a WHERE a.inbound_message_id = m.id)
                """).query(String.class).list()).as("still waiting for a review").containsExactly("R-CONFLICT");
        assertThatThrownBy(() -> jdbc.sql("UPDATE inbound_message SET detail = 'x'").update()).hasMessageContaining("append only");
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM operator_action").update()).hasMessageContaining("append only");
        assertThatThrownBy(() -> jdbc.sql("UPDATE payment SET state = 'RECEIVED' WHERE id = ?").param(payment).update())
                .hasMessageContaining("cannot move from REVERSED to RECEIVED");

        message(jdbc, "SIMB", "R-APPLIED");
        assertThatThrownBy(() -> message(jdbc, "SIMA", "R-APPLIED")).isInstanceOf(DataAccessException.class);
    }

    private static void message(JdbcClient jdbc, String bank, String id) {
        jdbc.sql("""
                INSERT INTO inbound_message (message_id, participant_code, message_type, payload, outcome)
                VALUES (?, ?, 'PaymentStatusReport', '{}', 'UNMATCHED')
                """).params(id, bank).update();
    }

    private static UUID reversedPayment(JdbcClient jdbc) {
        long payer = jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES ('C-1', 'Customer', 'LIABILITY', 'ZAR') RETURNING id")
                .query(Long.class).single();
        UUID payment = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency)
                VALUES (?, 'REVERSED', ?, 'SIMA', 'B-1', 100, 'ZAR')
                """).params(payment, payer).update();
        return payment;
    }

    private static void migrate(String url, String version) {
        Flyway.configure().dataSource(url, "settle", "settle").schemas("settle").defaultSchema("settle")
                .placeholders(Map.of("settle_app_password", "settle_app"))
                .target(version.equals("latest") ? MigrationVersion.LATEST : MigrationVersion.fromVersion(version))
                .load().migrate();
    }
}
