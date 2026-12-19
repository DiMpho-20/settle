package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.support.IntegrationTest;
import java.sql.SQLException;
import java.util.Currency;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.TransactionDefinition;

/**
 * Forces real serialization failures and deadlocks in PostgreSQL and checks they are retried.
 * The transactions only touch the {@code version} column of balance rows, so no ledger invariant
 * is affected.
 */
@IntegrationTest
class TransactionRunnerTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired
    TransactionRunner runner;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    Ledger ledger;

    @Test
    void serializationFailureIsRetried() throws Exception {
        long account = newAccount();
        long retriesBefore = runner.retryCount();
        CyclicBarrier bothHaveRead = new CyclicBarrier(2);

        Runnable work = () -> {
            AtomicInteger attempt = new AtomicInteger();
            runner.run(TransactionDefinition.ISOLATION_REPEATABLE_READ, status -> {
                jdbc.sql("SELECT version FROM account_balance WHERE account_id = ?").param(account).query(Long.class).single();
                if (attempt.incrementAndGet() == 1) {
                    await(bothHaveRead); // both transactions take their snapshot before either writes
                }
                return jdbc.sql("UPDATE account_balance SET version = version + 1 WHERE account_id = ?").param(account).update();
            });
        };

        runTogether(work, work);

        assertThat(version(account)).isEqualTo(2);
        assertThat(runner.retryCount() - retriesBefore).isGreaterThanOrEqualTo(1);
    }

    @Test
    void deadlockIsRetried() throws Exception {
        long a = newAccount();
        long b = newAccount();
        long retriesBefore = runner.retryCount();
        CyclicBarrier bothHoldFirstLock = new CyclicBarrier(2);

        // Locking in opposite orders is exactly what the ledger's ascending-id rule prevents.
        runTogether(() -> lockBoth(a, b, bothHoldFirstLock), () -> lockBoth(b, a, bothHoldFirstLock));

        assertThat(version(a)).isEqualTo(2);
        assertThat(version(b)).isEqualTo(2);
        assertThat(runner.retryCount() - retriesBefore).isGreaterThanOrEqualTo(1);
    }

    @Test
    void nonRetryableFailurePropagatesImmediately() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> runner.run(status -> {
                    calls.incrementAndGet();
                    throw new IllegalStateException("business failure");
                }))
                .isInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(1);
    }

    @Test
    void givesUpAfterMaxAttempts() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> runner.run(status -> {
                    calls.incrementAndGet();
                    throw new DataAccessResourceFailureException("x", new SQLException("serialization", "40001"));
                }))
                .isInstanceOf(DataAccessResourceFailureException.class);
        assertThat(calls).hasValue(TransactionRunner.MAX_ATTEMPTS);
    }

    @Test
    void joinsAnOuterTransactionWithoutRetryingInside() {
        AtomicInteger inner = new AtomicInteger();
        assertThatThrownBy(() -> runner.run(outer -> runner.run(status -> {
                    inner.incrementAndGet();
                    throw new DataAccessResourceFailureException("x", new SQLException("serialization", "40001"));
                })))
                .isInstanceOf(DataAccessResourceFailureException.class);
        // The outer runner retries the whole unit; the inner call never retries on its own.
        assertThat(inner).hasValue(TransactionRunner.MAX_ATTEMPTS);
    }

    private void lockBoth(long first, long second, CyclicBarrier barrier) {
        AtomicInteger attempt = new AtomicInteger();
        runner.run(status -> {
            bump(first);
            if (attempt.incrementAndGet() == 1) {
                await(barrier);
            }
            bump(second);
            return null;
        });
    }

    private void bump(long account) {
        jdbc.sql("UPDATE account_balance SET version = version + 1 WHERE account_id = ?").param(account).update();
    }

    private long newAccount() {
        Account account = ledger.openAccount("TR-" + UUID.randomUUID(), "runner test", AccountType.ASSET, ZAR);
        return account.id().value();
    }

    private long version(long account) {
        return jdbc.sql("SELECT version FROM account_balance WHERE account_id = ?").param(account).query(Long.class).single();
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void runTogether(Runnable first, Runnable second) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> a = executor.submit(first);
            Future<?> b = executor.submit(second);
            a.get(30, TimeUnit.SECONDS);
            b.get(30, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }
}
