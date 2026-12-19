package dev.settle.core.db;

import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a unit of work in a database transaction and retries it when PostgreSQL aborts it with a
 * serialization failure (SQLSTATE 40001) or a deadlock (40P01). Both mean "this transaction lost a
 * race and was rolled back entirely", so running the whole callback again is safe.
 *
 * <p>Retries only happen at the outermost transaction. If a transaction is already active the
 * callback joins it and any failure propagates, because only the owner of the transaction can
 * restart it from the beginning.
 */
@Component
public class TransactionRunner {

    private static final Logger log = LoggerFactory.getLogger(TransactionRunner.class);

    static final int MAX_ATTEMPTS = 5;
    static final Duration BASE_BACKOFF = Duration.ofMillis(5);

    private final PlatformTransactionManager transactionManager;
    private final AtomicLong retries = new AtomicLong();

    public TransactionRunner(PlatformTransactionManager transactionManager) {
        this.transactionManager = transactionManager;
    }

    /** Runs {@code work} at READ COMMITTED. */
    public <T> T run(TransactionCallback<T> work) {
        return run(TransactionDefinition.ISOLATION_READ_COMMITTED, work);
    }

    /** Runs {@code work} at the given isolation level (a {@link TransactionDefinition} constant). */
    public <T> T run(int isolationLevel, TransactionCallback<T> work) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setIsolationLevel(isolationLevel);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            return template.execute(work);
        }
        for (int attempt = 1; ; attempt++) {
            try {
                return template.execute(work);
            } catch (RuntimeException e) {
                String sqlState = retryableSqlState(e);
                if (sqlState == null || attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                retries.incrementAndGet();
                log.warn("Transaction attempt {} failed with SQLSTATE {}; retrying", attempt, sqlState);
                backOff(attempt);
            }
        }
    }

    /** Total retries since start-up. Exposed for tests and, later, metrics. */
    public long retryCount() {
        return retries.get();
    }

    static String retryableSqlState(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                String state = sql.getSQLState();
                if ("40001".equals(state) || "40P01".equals(state)) {
                    return state;
                }
            }
        }
        return null;
    }

    private static void backOff(int attempt) {
        long ceiling = BASE_BACKOFF.toMillis() << (attempt - 1);
        long sleep = ThreadLocalRandom.current().nextLong(ceiling / 2, ceiling + 1); // jitter de-synchronises retries
        try {
            Thread.sleep(sleep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while backing off", e);
        }
    }
}
