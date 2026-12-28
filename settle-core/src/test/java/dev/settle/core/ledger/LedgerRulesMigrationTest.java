package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.PostgresTestcontainer;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** V14 to V16 on a database that is already in use. */
class LedgerRulesMigrationTest {

    static final AtomicInteger COUNTER = new AtomicInteger();

    String url;
    JdbcClient jdbc;
    TransactionTemplate tx;
    long payer;
    long transit;

    @BeforeEach
    void databaseInUseAtV13() {
        String name = "ledger_rules_" + ProcessHandle.current().pid() + "_" + COUNTER.incrementAndGet();
        PostgresTestcontainer.ownerJdbcClient().sql("CREATE DATABASE " + name).update();
        url = PostgresTestcontainer.jdbcUrl(name);
        migrate("13");
        var dataSource = new DriverManagerDataSource(url, "settle", "settle");
        jdbc = JdbcClient.create(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        payer = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");
        transit = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");
    }

    @Test
    void historyIsKeptAndClosedAndOldKeysAreMarkedAsOld() {
        String payment = "payment:" + UUID.randomUUID();
        long accepted = entry("PAYMENT_ACCEPTED", payment, payer, transit);
        entry("PAYMENT_REVERSED", payment, transit, payer);
        jdbc.sql("INSERT INTO idempotency_key (scope, idempotency_key, fingerprint) VALUES ('s', 'k', repeat('0', 64))").update();
        List<Map<String, Object>> entries = history("SELECT id, entry_type, reference, currency, created_at FROM journal_entry ORDER BY id");
        List<Map<String, Object>> postings = history("SELECT * FROM posting ORDER BY id");

        migrate("latest");

        assertThat(history("SELECT id, entry_type, reference, currency, created_at FROM journal_entry ORDER BY id")).isEqualTo(entries);
        assertThat(history("SELECT * FROM posting ORDER BY id")).isEqualTo(postings);
        assertThatThrownBy(() -> insertPostings(accepted, payer, transit))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("closed");
        assertThatThrownBy(() -> entry("PAYMENT_CLEARED", payment, transit, payer)).isInstanceOf(DataAccessException.class);
        assertThat(entry("PAYMENT_ACCEPTED", "payment:" + UUID.randomUUID(), payer, transit)).isGreaterThan(accepted);
        assertThat(jdbc.sql("SELECT fingerprint_version FROM idempotency_key").query(Integer.class).single()).isEqualTo(1);
    }

    @Test
    void entriesWrittenUnderV15StayAsTheyAreAndClosed() {
        migrate("15");
        long old = entry("PAYMENT_ACCEPTED", "payment:" + UUID.randomUUID(), payer, transit);
        List<Map<String, Object>> entries = history("SELECT * FROM journal_entry ORDER BY id");

        migrate("latest");

        assertThat(history("SELECT * FROM journal_entry ORDER BY id")).isEqualTo(entries);
        assertThatThrownBy(() -> insertPostings(old, payer, transit))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("closed");
        assertThat(entry("PAYMENT_ACCEPTED", "payment:" + UUID.randomUUID(), payer, transit)).isGreaterThan(old);
    }

    /**
     * A dump keeps each entry's transaction number, and the server it is restored to counts from its
     * own. Sooner or later a transaction there gets the number of an old entry.
     */
    @Test
    void aRestoredEntryStaysClosedToTheTransactionThatGetsItsNumber() {
        migrate("latest");
        long restored = entry("PAYMENT_ACCEPTED", "payment:" + UUID.randomUUID(), payer, transit);

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            jdbc.sql("SET LOCAL session_replication_role = replica").update(); // no triggers, as when a dump is loaded
            jdbc.sql("UPDATE journal_entry SET created_in = pg_current_xact_id() WHERE id = ?").param(restored).update();
            jdbc.sql("SET LOCAL session_replication_role = origin").update();
            insertPostings(restored, payer, transit);
        })).isInstanceOf(DataAccessException.class).hasMessageContaining("closed");
    }

    /** Someone has to look at such a payment. A migration must not decide which entry was right. */
    @Test
    void aPaymentThatWasClearedAndReversedStopsTheMigrationByName() {
        String payment = "payment:" + UUID.randomUUID();
        entry("PAYMENT_CLEARED", payment, transit, payer);
        entry("PAYMENT_REVERSED", payment, transit, payer);

        assertThatThrownBy(() -> migrate("latest")).isInstanceOf(FlywayException.class)
                .hasMessageContaining("both cleared and reversed").hasMessageContaining(payment);
        assertThat(jdbc.sql("SELECT count(*) FROM journal_entry").query(Long.class).single()).isEqualTo(2);
    }

    private long entry(String type, String reference, long debit, long credit) {
        return tx.execute(status -> {
            long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES (?, 'ZAR', ?) RETURNING id")
                    .params(type, reference).query(Long.class).single();
            insertPostings(entry, debit, credit);
            return entry;
        });
    }

    private void insertPostings(long entry, long debit, long credit) {
        jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, 1), (?, ?, -1)")
                .params(entry, debit, entry, credit).update();
    }

    private List<Map<String, Object>> history(String sql) {
        return jdbc.sql(sql).query().listOfRows();
    }

    private void migrate(String version) {
        Flyway.configure().dataSource(url, "settle", "settle").schemas("settle").defaultSchema("settle")
                .placeholders(Map.of("settle_app_password", "settle_app"))
                .target(version.equals("latest") ? MigrationVersion.LATEST : MigrationVersion.fromVersion(version))
                .load().migrate();
    }
}
