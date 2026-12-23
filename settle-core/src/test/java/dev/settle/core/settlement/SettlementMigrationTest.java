package dev.settle.core.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.PostgresTestcontainer;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Payments that cleared before there were settlement cycles are not left out of settlement. */
class SettlementMigrationTest {

    @Test
    void paymentsClearedBeforeV12GetACatchUpCycle() {
        String name = "upgrade_" + ProcessHandle.current().pid();
        PostgresTestcontainer.ownerJdbcClient().sql("CREATE DATABASE " + name).update();
        String url = PostgresTestcontainer.jdbcUrl(name);
        migrate(url, "11");
        JdbcClient jdbc = JdbcClient.create(new DriverManagerDataSource(url, "settle", "settle"));
        jdbc.sql("INSERT INTO participant (code, name, base_url) VALUES ('SIMA', 'x', 'http://localhost:1')").update();
        long payer = jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES ('P', 'x', 'LIABILITY', 'ZAR') RETURNING id")
                .query(Long.class).single();
        UUID cleared = payment(jdbc, payer, "CLEARED");
        UUID reversed = payment(jdbc, payer, "REVERSED");

        migrate(url, "latest");

        assertThat(jdbc.sql("""
                        SELECT p.cleared_at = (SELECT occurred_at FROM payment_transition t WHERE t.payment_id = p.id)
                               AND p.cleared_at > c.opens_at AND p.cleared_at < c.closes_at AND c.status = 'OPEN' AND c.currency = 'ZAR'
                               AND c.closes_at <= now()
                          FROM payment p JOIN settlement_cycle c ON c.id = p.settlement_cycle_id WHERE p.id = ?
                        """).param(cleared).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT settlement_cycle_id IS NULL AND cleared_at IS NULL FROM payment WHERE id = ?")
                .param(reversed).query(Boolean.class).single()).isTrue();
        assertThat(jdbc.sql("SELECT count(*) FROM settlement_cycle").query(Long.class).single()).isEqualTo(1);
    }

    private static UUID payment(JdbcClient jdbc, long payer, String state) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency)
                VALUES (?, ?, ?, 'SIMA', 'B-1', 100, 'ZAR')
                """).params(id, state, payer).update();
        jdbc.sql("INSERT INTO payment_transition (payment_id, from_state, to_state, cause, occurred_at) VALUES (?, 'ROUTED', ?, 'x', now() - interval '3 days')")
                .params(id, state).update();
        return id;
    }

    private static void migrate(String url, String version) {
        Flyway.configure().dataSource(url, "settle", "settle").schemas("settle").defaultSchema("settle")
                .placeholders(java.util.Map.of("settle_app_password", "settle_app"))
                .target(version.equals("latest") ? MigrationVersion.LATEST : MigrationVersion.fromVersion(version))
                .load().migrate();
    }
}
