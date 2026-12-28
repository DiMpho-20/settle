package dev.settle.core.paymentswitch;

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

/** V17 on a database that is already in use. Every other test runs it on an empty one. */
class AttemptOutcomeMigrationTest {

    @Test
    void earlierAttemptsAreKeptAndTheNewOutcomeIsAllowedForBothKinds() {
        String name = "attempt_outcomes_" + ProcessHandle.current().pid();
        PostgresTestcontainer.ownerJdbcClient().sql("CREATE DATABASE " + name).update();
        String url = PostgresTestcontainer.jdbcUrl(name);
        migrate(url, "16");
        JdbcClient jdbc = JdbcClient.create(new DriverManagerDataSource(url, "settle", "settle"));
        UUID message = instruction(jdbc);
        for (String outcome : List.of("DELIVERED", "HTTP_ERROR", "TIMEOUT", "CONNECTION_ERROR")) {
            attempt(jdbc, message, "INSTRUCTION", outcome);
        }
        for (String outcome : List.of("ANSWERED", "NOT_RECEIVED", "INVALID_ANSWER", "HTTP_ERROR", "TIMEOUT", "CONNECTION_ERROR")) {
            attempt(jdbc, message, "ENQUIRY", outcome);
        }
        assertThatThrownBy(() -> attempt(jdbc, message, "ENQUIRY", "TOO_LARGE")).isInstanceOf(DataAccessException.class);
        List<Map<String, Object>> before = jdbc.sql("SELECT * FROM payment_attempt ORDER BY id").query().listOfRows();

        migrate(url, "latest");

        assertThat(jdbc.sql("SELECT * FROM payment_attempt ORDER BY id").query().listOfRows()).isEqualTo(before);
        attempt(jdbc, message, "INSTRUCTION", "TOO_LARGE");
        attempt(jdbc, message, "ENQUIRY", "TOO_LARGE");
        assertThatThrownBy(() -> attempt(jdbc, message, "INSTRUCTION", "ANSWERED")).isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> attempt(jdbc, message, "ENQUIRY", "DELIVERED")).isInstanceOf(DataAccessException.class);
    }

    private static UUID instruction(JdbcClient jdbc) {
        jdbc.sql("INSERT INTO participant (code, name, base_url) VALUES ('SIMA', 'Bank', 'http://localhost:1')").update();
        long payer = jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES ('C-1', 'Customer', 'LIABILITY', 'ZAR') RETURNING id")
                .query(Long.class).single();
        UUID payment = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency)
                VALUES (?, 'REJECTED', ?, 'SIMA', 'B-1', 100, 'ZAR')
                """).params(payment, payer).update();
        UUID message = UUID.randomUUID();
        jdbc.sql("INSERT INTO payment_instruction (message_id, payment_id, participant_code, payload) VALUES (?, ?, 'SIMA', '{}')")
                .params(message, payment).update();
        return message;
    }

    private static void attempt(JdbcClient jdbc, UUID message, String kind, String outcome) {
        jdbc.sql("INSERT INTO payment_attempt (message_id, kind, outcome, duration_ms) VALUES (?, ?, ?, 1)")
                .params(message, kind, outcome).update();
    }

    private static void migrate(String url, String version) {
        Flyway.configure().dataSource(url, "settle", "settle").schemas("settle").defaultSchema("settle")
                .placeholders(Map.of("settle_app_password", "settle_app"))
                .target(version.equals("latest") ? MigrationVersion.LATEST : MigrationVersion.fromVersion(version))
                .load().migrate();
    }
}
