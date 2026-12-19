package dev.settle.core.concurrency;

import dev.settle.core.ledger.AccountId;
import javax.sql.DataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A deliberately naive transfer, kept in test code only to prove the tests catch it.
 *
 * <p>It reads balances without locking, decides in Java, then writes the balance it computed
 * ("read-modify-write"). Under READ COMMITTED two concurrent transfers can both read the same
 * starting balance, and the second write silently overwrites the first: a lost update. It still
 * writes balanced postings, so the damage shows up as a cached balance that no longer matches
 * its postings (L4) and, with floors, as an account overdrawn beyond its limit (L6).
 */
final class NaiveTransferService implements TransferService {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final long thinkTimeMillis;

    NaiveTransferService(DataSource dataSource, long thinkTimeMillis) {
        this.jdbc = JdbcClient.create(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.thinkTimeMillis = thinkTimeMillis;
    }

    @Override
    public void transfer(AccountId from, AccountId to, long minorUnits) {
        tx.executeWithoutResult(status -> {
            long fromBalance = balance(from);
            long toBalance = balance(to);
            Long floor = holderFloor(from);
            int sign = normalSign(from);
            // Debiting the payer adds +amount in ledger terms; holder balance = balance * normal_sign.
            if (floor != null && (fromBalance + minorUnits) * sign < floor) {
                throw new IllegalStateException("insufficient funds");
            }
            pause();

            long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency) "
                            + "SELECT 'NAIVE_TRANSFER', currency FROM account WHERE id = ? RETURNING id")
                    .param(from.value()).query(Long.class).single();
            // Money leaves "from" (credit) and arrives at "to" (debit) in ledger-sign terms for
            // customer liability accounts: debit the payer, credit the payee.
            jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, ?), (?, ?, ?)")
                    .params(entry, from.value(), minorUnits, entry, to.value(), -minorUnits).update();
            jdbc.sql("UPDATE account_balance SET balance = ? WHERE account_id = ?")
                    .params(fromBalance + minorUnits, from.value()).update();
            jdbc.sql("UPDATE account_balance SET balance = ? WHERE account_id = ?")
                    .params(toBalance - minorUnits, to.value()).update();
        });
    }

    private long balance(AccountId id) {
        return jdbc.sql("SELECT balance FROM account_balance WHERE account_id = ?")
                .param(id.value()).query(Long.class).single();
    }

    private Long holderFloor(AccountId id) {
        return jdbc.sql("SELECT holder_floor FROM account_balance WHERE account_id = ?")
                .param(id.value()).query(Long.class).optional().orElse(null);
    }

    private int normalSign(AccountId id) {
        return jdbc.sql("SELECT normal_sign FROM account_balance WHERE account_id = ?")
                .param(id.value()).query(Integer.class).single();
    }

    private void pause() {
        if (thinkTimeMillis > 0) {
            try {
                Thread.sleep(thinkTimeMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
