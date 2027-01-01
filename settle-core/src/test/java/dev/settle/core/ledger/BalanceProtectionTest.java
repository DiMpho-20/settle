package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.PostgresTestcontainer;
import java.util.Currency;
import java.util.Map;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** L4 and P3 in the database: a balance changes only with a posting, and a payment starts as received. */
@IntegrationTest
class BalanceProtectionTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    /** Connected with the role that the application has. */
    @Autowired JdbcClient app;
    @Autowired LedgerFixtures fixtures;

    final JdbcClient owner = PostgresTestcontainer.ownerJdbcClient();

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE account_balance SET balance = balance + 1 WHERE account_id = :id",
        "UPDATE account_balance SET balance = 0, holder_floor = NULL WHERE account_id = :id",
        "UPDATE account_balance SET normal_sign = -normal_sign WHERE account_id = :id",
        "DELETE FROM account_balance WHERE account_id = :id",
        "INSERT INTO account_balance (account_id, normal_sign, balance) VALUES (:id, 1, 5)",
        "ALTER TABLE posting DISABLE TRIGGER posting_changes_balance",
        "SET session_replication_role = replica",
        "CREATE TRIGGER mine AFTER INSERT ON posting FOR EACH ROW EXECUTE FUNCTION apply_posting_to_balance()"})
    void theApplicationCannotWriteABalance(String sql) {
        long account = fixtures.customer(ZAR, 5_000).id().value();
        assertThatThrownBy(() -> {
            var statement = app.sql(sql);
            (sql.contains(":id") ? statement.param("id", account) : statement).update();
        }).hasStackTraceContaining(sql.startsWith("ALTER") ? "must be owner" : "permission denied");
        assertThat(balance(account)).isEqualTo(-5_000);
    }

    /** A temporary table is the one kind of table that the application's role can create. */
    @Test
    void theApplicationCannotBorrowTheFunctionThatWritesBalances() {
        long account = fixtures.customer(ZAR, 5_000).id().value();
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
            app.sql("CREATE TEMPORARY TABLE mine (account_id bigint, amount bigint) ON COMMIT DROP").update();
            assertThatThrownBy(() -> app.sql("CREATE TRIGGER t AFTER INSERT ON mine FOR EACH ROW EXECUTE FUNCTION settle.apply_posting_to_balance()").update())
                    .hasStackTraceContaining("permission denied for function");
            status.setRollbackOnly();
        });
        assertThat(balance(account)).isEqualTo(-5_000);
    }

    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

    @Test
    void notEvenTheOwnerChangesABalanceByAccident() {
        long account = fixtures.customer(ZAR, 5_000).id().value();
        assertThatThrownBy(() -> owner.sql("UPDATE account_balance SET balance = balance - 1 WHERE account_id = ?").param(account).update())
                .hasMessageContaining("changes only with a posting");
        assertThat(balance(account)).isEqualTo(-5_000);
    }

    @Test
    void aPaymentCannotBeCreatedInALaterState() {
        long payer = fixtures.customer(ZAR, 5_000).id().value();
        long payee = fixtures.customer(ZAR, 0).id().value();
        long entry = app.sql("SELECT max(id) FROM journal_entry").query(Long.class).single();
        for (JdbcClient role : java.util.List.of(app, owner)) {
            for (String values : java.util.List.of("'COMPLETED', " + entry + ", NULL", "'REJECTED', NULL, 'INSUFFICIENT_FUNDS'",
                    "'ACCEPTED', NULL, NULL", "'REVERSED', NULL, NULL", "'RECEIVED', " + entry + ", NULL")) {
                assertThatThrownBy(() -> role.sql("""
                        INSERT INTO payment (id, state, journal_entry_id, rejection_reason, payer_account_id, payee_account_id, amount, currency, next_check_at)
                        VALUES (?, %s, ?, ?, 100, 'ZAR', NULL)""".formatted(values)).params(UUID.randomUUID(), payer, payee).update())
                        .as(values).hasMessageContaining("has to start as RECEIVED");
            }
        }
    }

    /** What the live database goes through: the protection arrives while there are balances and payments. */
    @Test
    void aDatabaseInUseKeepsItsBalancesAndGoesOn() {
        String name = "used_" + UUID.randomUUID().toString().replace("-", "");
        owner.sql("CREATE DATABASE " + name).update();
        String url = PostgresTestcontainer.jdbcUrl(name);
        flyway(url, "30").migrate();
        JdbcClient before = JdbcClient.create(new DriverManagerDataSource(url, "settle", "settle"));
        long alice = SqlFixtures.account(before, "LIABILITY", "ZAR");
        long bob = SqlFixtures.account(before, "LIABILITY", "ZAR");
        before.sql("""
                WITH e AS (INSERT INTO journal_entry (entry_type, currency) VALUES ('TEST', 'ZAR') RETURNING id)
                INSERT INTO posting (journal_entry_id, account_id, amount) SELECT id, unnest(ARRAY[%d, %d]), unnest(ARRAY[700, -700]) FROM e
                """.formatted(alice, bob)).update();
        before.sql("UPDATE account_balance SET balance = CASE account_id WHEN ? THEN 700 ELSE -700 END").param(alice).update();
        long closed = SqlFixtures.account(before, "LIABILITY", "ZAR");
        before.sql("UPDATE account_balance SET closed_at = now() WHERE account_id = ?").param(closed).update();
        UUID payment = UUID.randomUUID();
        before.sql("INSERT INTO payment (id, state, payer_account_id, payee_account_id, amount, currency, rejection_reason) VALUES (?, 'REJECTED', ?, ?, 5, 'ZAR', 'X')")
                .params(payment, alice, bob).update();

        flyway(url, "latest").migrate();

        Ledger ledger = Ledger.forDataSource(new DriverManagerDataSource(url, "settle_app", "settle_app"));
        ledger.post(JournalEntryRequest.builder("TEST", ZAR).debit(new AccountId(alice), 50).credit(new AccountId(bob), 50).build());
        assertThat(before.sql("SELECT balance FROM account_balance ORDER BY account_id").query(Long.class).list()).containsExactly(750L, -750L, 0L);
        assertThatThrownBy(() -> ledger.post(JournalEntryRequest.builder("TEST", ZAR).debit(new AccountId(alice), 5).credit(new AccountId(closed), 5).build()))
                .hasMessageContaining("is closed");
        assertThat(ledger.verifyBalances()).isEmpty();
        assertThat(before.sql("SELECT state FROM payment WHERE id = ?").param(payment).query(String.class).single()).isEqualTo("REJECTED");
    }

    private static Flyway flyway(String url, String target) {
        return Flyway.configure().dataSource(url, "settle", "settle").schemas("settle").defaultSchema("settle")
                .placeholders(Map.of("settle_app_password", "settle_app")).target(target).load();
    }

    private long balance(long account) {
        return app.sql("SELECT balance FROM account_balance WHERE account_id = ?").param(account).query(Long.class).single();
    }
}
