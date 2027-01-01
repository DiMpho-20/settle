package dev.settle.core.invariants;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.PostgresTestcontainer;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The command an operator or a chaos run uses, against databases of its own. */
class InvariantCheckCommandTest {

    record Outcome(int exitCode, String output) {}

    @Test
    void aHealthyDatabasePasses() {
        try (IsolatedDatabase database = IsolatedDatabase.create(2)) {
            Outcome outcome = check(PostgresTestcontainer.jdbcUrl(database.name()), "--stuck-after=1s");

            assertThat(outcome.output()).contains("ok   L1", "ok   P5", "ok   V1", "ok   V2", "All checks passed.");
            assertThat(outcome.exitCode()).isZero();
        }
    }

    @Test
    void unfinishedWorkIsReportedOnlyWhenAskedForAndOldEnough() {
        try (IsolatedDatabase database = IsolatedDatabase.create(2)) {
            UUID payment = acceptedTenMinutesAgo(database.jdbc());
            String url = PostgresTestcontainer.jdbcUrl(database.name());

            Outcome strict = check(url, "--stuck-after=5m");
            assertThat(strict.output()).contains("FAIL V1", "FAIL V2", payment.toString());
            // The planted payment has no ledger entry either, which is a safety violation of its own.
            assertThat(strict.output()).contains("FAIL P4");
            assertThat(strict.exitCode()).isEqualTo(1);

            assertThat(check(url, "--stuck-after=15m").output()).contains("ok   V1", "ok   V2");
            assertThat(check(url).output()).doesNotContain("V1");
        }
    }

    @Test
    void anUnreachableDatabaseIsNotAPass() {
        assertThat(check("jdbc:postgresql://localhost:1/none").exitCode()).isEqualTo(2);
    }

    /** A backup that an earlier version made. */
    @Test
    void anOlderDatabaseIsCheckedOnlyAfterItWasMigrated() {
        String name = "older_" + UUID.randomUUID().toString().replace("-", "");
        PostgresTestcontainer.ownerJdbcClient().sql("CREATE DATABASE " + name).update();
        String url = PostgresTestcontainer.jdbcUrl(name);
        Flyway.configure().dataSource(url, "settle", "settle").schemas("settle").defaultSchema("settle")
                .placeholders(Map.of("settle_app_password", "settle_app")).target("23").load().migrate();

        Outcome asItIs = check(url);
        assertThat(asItIs.output()).contains("the database lacks a table or column of this version", "--migrate");
        assertThat(asItIs.exitCode()).isEqualTo(2);

        Outcome migrated = check(url, "--migrate");
        assertThat(migrated.output()).contains("All checks passed.");
        assertThat(migrated.exitCode()).isZero();
    }

    private static UUID acceptedTenMinutesAgo(JdbcClient jdbc) {
        UUID payment = UUID.randomUUID();
        jdbc.sql("INSERT INTO participant (code, name, base_url) VALUES ('SIMA', 'x', 'http://localhost:1')").update();
        long payer = jdbc.sql("""
                INSERT INTO account (code, name, type, currency) VALUES ('CUST-X', 'x', 'LIABILITY', 'ZAR') RETURNING id
                """).query(Long.class).single();
        jdbc.sql("""
                INSERT INTO payment (id, state, payer_account_id, creditor_agent, creditor_account, amount, currency, created_at)
                VALUES (:id, 'RECEIVED', :payer, 'SIMA', 'B-1', 100, 'ZAR', now() - interval '10 minutes')
                """).param("id", payment).param("payer", payer).update();
        // One statement, because an accepted payment without an outbox event is refused.
        jdbc.sql("""
                WITH p AS (UPDATE payment SET state = 'ACCEPTED', next_check_at = now() WHERE id = :id RETURNING id)
                INSERT INTO outbox_event (event_type, payment_id, attempt_limit, next_attempt_at, created_at)
                SELECT 'SEND_INSTRUCTION', id, 10, now(), now() - interval '10 minutes' FROM p
                """).param("id", payment).update();
        return payment;
    }

    private static Outcome check(String url, String... options) {
        var output = new ByteArrayOutputStream();
        String[] args = new String[options.length + 3];
        args[0] = InvariantCheckCommand.FLAG;
        args[1] = "--spring.datasource.url=" + url;
        args[2] = "--spring.datasource.hikari.connection-timeout=1000";
        System.arraycopy(options, 0, args, 3, options.length);
        int exitCode = InvariantCheckCommand.run(args, new PrintStream(output, true));
        System.out.println(output);
        return new Outcome(exitCode, output.toString());
    }
}
