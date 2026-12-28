package dev.settle.core.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.settle.core.db.TransactionRunner;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import dev.settle.core.support.PostgresTestcontainer;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Currency;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;

/** What a client is told when PostgreSQL gives up. The errors are PostgreSQL's own. */
@IntegrationTest
class TemporaryFailureResponseTest {

    @Autowired ApiExceptionHandler handler;
    @Autowired TransactionRunner tx;
    @Autowired JdbcClient jdbc;
    @Autowired LedgerFixtures fixtures;

    @Test
    void aStatementThatTakesTooLongIs503() {
        assertTemporary(failure(() -> tx.run(status -> {
            jdbc.sql("SET LOCAL statement_timeout = '50ms'").update();
            return jdbc.sql("SELECT 1 FROM pg_sleep(5)").query(Integer.class).single();
        })), "57014");
    }

    @Test
    void aLockThatIsNotFreeInTimeIs503() throws SQLException {
        long account = fixtures.customer(Currency.getInstance("ZAR"), 0).id().value();
        try (Connection holder = PostgresTestcontainer.ownerConnection()) {
            holder.createStatement().execute("SELECT 1 FROM account_balance WHERE account_id = " + account + " FOR UPDATE");
            assertTemporary(failure(() -> tx.run(status -> {
                jdbc.sql("SET LOCAL lock_timeout = '50ms'").update();
                return jdbc.sql("SELECT 1 FROM account_balance WHERE account_id = ? FOR UPDATE").param(account).query(Integer.class).single();
            })), "55P03");
            holder.rollback();
        }
    }

    /** Two transactions that take two locks in opposite order. The loser runs again and both succeed. */
    @Test
    void aDeadlockIsRetriedAndOnlyOneThatOutlivesItsRetriesIs503() throws Exception {
        CyclicBarrier bothHaveOne = new CyclicBarrier(2);
        AtomicInteger runs = new AtomicInteger();
        try (ExecutorService clients = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> forth = clients.submit(() -> twoLocks(1, 2, bothHaveOne, runs));
            Future<Integer> back = clients.submit(() -> twoLocks(2, 1, bothHaveOne, runs));
            assertThat(forth.get(20, TimeUnit.SECONDS) + back.get(20, TimeUnit.SECONDS)).isEqualTo(2);
        }
        assertThat(runs.get()).as("one of the two ran again").isEqualTo(3);

        AtomicInteger attempts = new AtomicInteger();
        assertTemporary(failure(() -> tx.run(status -> {
            attempts.incrementAndGet();
            return jdbc.sql("DO $$ BEGIN RAISE EXCEPTION 'again' USING ERRCODE = 'deadlock_detected'; END $$").update();
        })), "40P01");
        assertThat(attempts.get()).isEqualTo(5);
    }

    @Test
    void aConnectionThatIsLostIs503() {
        assertTemporary(failure(() -> tx.run(status -> {
            int own = jdbc.sql("SELECT pg_backend_pid()").query(Integer.class).single();
            PostgresTestcontainer.ownerJdbcClient().sql("SELECT pg_terminate_backend(?)").param(own).query(Boolean.class).single();
            return jdbc.sql("SELECT 1").query(Integer.class).single();
        })), null);
    }

    @Test
    void aPoolWithoutAFreeConnectionIs503() throws SQLException {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(PostgresTestcontainer.jdbcUrl("settle"));
        config.setUsername("settle");
        config.setPassword("settle");
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(250);
        try (HikariDataSource small = new HikariDataSource(config); Connection only = small.getConnection()) {
            assertThat(only.isValid(1)).isTrue();
            assertTemporary(failure(() -> JdbcClient.create(small).sql("SELECT 1").query(Integer.class).single()), null);
        }
    }

    @Test
    void aMistakeIsStill500() {
        ResponseEntity<?> response = handler.unexpected(failure(() -> jdbc.sql("SELECT 1 / 0").query(Integer.class).single()));
        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertThat(response.getHeaders().getFirst("Retry-After")).isNull();
    }

    private int twoLocks(int first, int second, CyclicBarrier bothHaveOne, AtomicInteger runs) {
        return tx.run(status -> {
            boolean firstRun = runs.incrementAndGet() <= 2;
            lock(first);
            if (firstRun) {
                try {
                    bothHaveOne.await(5, TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            lock(second);
            return 1;
        });
    }

    /** Advisory locks of this test alone. */
    private void lock(int number) {
        jdbc.sql("SELECT 1 FROM pg_advisory_xact_lock(20260014, ?)").param(number).query(Integer.class).single();
    }

    private static RuntimeException failure(Runnable work) {
        RuntimeException failure = catchThrowableOfType(RuntimeException.class, work::run);
        assertThat(failure).isNotNull();
        return failure;
    }

    private void assertTemporary(RuntimeException failure, String sqlState) {
        if (sqlState != null) {
            assertThat(Stream.iterate((Throwable) failure, t -> t != null, Throwable::getCause)
                    .filter(SQLException.class::isInstance).map(t -> ((SQLException) t).getSQLState())).contains(sqlState);
        }
        ResponseEntity<?> response = handler.unexpected(failure);
        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("2");
        assertThat(response.getBody().toString()).contains("temporarily-unavailable").doesNotContain("SQL", "deadlock", "Hikari");
    }
}
