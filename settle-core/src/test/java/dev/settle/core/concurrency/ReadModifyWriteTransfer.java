package dev.settle.core.concurrency;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.AccountId;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;

/**
 * The naive read-modify-write transfer under different concurrency-control strategies, for the
 * isolation-level experiment. Only {@link Strategy#OPTIMISTIC} changes the SQL; the others change
 * the isolation level and rely on PostgreSQL to abort conflicting transactions, which the
 * {@link TransactionRunner} then retries.
 */
final class ReadModifyWriteTransfer implements TransferService {

    enum Strategy {
        /** READ COMMITTED, no locks, no version check: expected to lose updates. */
        NAIVE_READ_COMMITTED(TransactionDefinition.ISOLATION_READ_COMMITTED),
        /** REPEATABLE READ: PostgreSQL aborts the second writer of a row (40001); retried. */
        REPEATABLE_READ(TransactionDefinition.ISOLATION_REPEATABLE_READ),
        /** SERIALIZABLE (SSI): aborts any non-serializable interleaving (40001); retried. */
        SERIALIZABLE(TransactionDefinition.ISOLATION_SERIALIZABLE),
        /** READ COMMITTED with a version column: UPDATE ... WHERE version = read version; retried on 0 rows. */
        OPTIMISTIC(TransactionDefinition.ISOLATION_READ_COMMITTED);

        final int isolation;

        Strategy(int isolation) {
            this.isolation = isolation;
        }
    }

    private final JdbcClient jdbc;
    private final TransactionRunner runner;
    private final Strategy strategy;

    ReadModifyWriteTransfer(DataSource dataSource, Strategy strategy) {
        this.jdbc = JdbcClient.create(dataSource);
        this.runner = new TransactionRunner(new DataSourceTransactionManager(dataSource));
        this.strategy = strategy;
    }

    TransactionRunner runner() {
        return runner;
    }

    @Override
    public void transfer(AccountId from, AccountId to, long minorUnits) {
        runner.run(strategy.isolation, status -> {
            Row fromRow = read(from);
            Row toRow = read(to);
            long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency) "
                            + "SELECT 'RMW_TRANSFER', currency FROM account WHERE id = ? RETURNING id")
                    .param(from.value()).query(Long.class).single();
            jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, ?), (?, ?, ?)")
                    .params(entry, from.value(), minorUnits, entry, to.value(), -minorUnits).update();
            // Update in ascending id order, as the ledger does, so this experiment measures
            // isolation strategies rather than deadlocks.
            if (from.value() < to.value()) {
                write(fromRow, fromRow.balance + minorUnits);
                write(toRow, toRow.balance - minorUnits);
            } else {
                write(toRow, toRow.balance - minorUnits);
                write(fromRow, fromRow.balance + minorUnits);
            }
            return null;
        });
    }

    private Row read(AccountId id) {
        return jdbc.sql("SELECT account_id, balance, version FROM account_balance WHERE account_id = ?")
                .param(id.value())
                .query((rs, n) -> new Row(rs.getLong(1), rs.getLong(2), rs.getLong(3)))
                .single();
    }

    private void write(Row row, long newBalance) {
        if (strategy == Strategy.OPTIMISTIC) {
            int updated = jdbc.sql("""
                            UPDATE account_balance SET balance = ?, version = version + 1
                             WHERE account_id = ? AND version = ?
                            """)
                    .params(newBalance, row.accountId, row.version).update();
            if (updated == 0) {
                // Someone changed the row since we read it. Signal a retryable conflict (40001).
                throw new ConcurrencyFailureException("version conflict",
                        new SQLException("optimistic version conflict", "40001"));
            }
        } else {
            jdbc.sql("UPDATE account_balance SET balance = ?, version = version + 1 WHERE account_id = ?")
                    .params(newBalance, row.accountId).update();
        }
    }

    private record Row(long accountId, long balance, long version) {}
}
