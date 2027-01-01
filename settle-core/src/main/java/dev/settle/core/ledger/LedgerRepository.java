package dev.settle.core.ledger;

import java.util.Collection;
import java.util.Currency;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** All ledger SQL. Package-private: other modules go through {@link Ledger}. */
@Repository
class LedgerRepository {

    private static final RowMapper<Account> ACCOUNT = (rs, row) -> new Account(
            new AccountId(rs.getLong("id")),
            rs.getString("code"),
            rs.getString("name"),
            AccountType.valueOf(rs.getString("type")),
            Currency.getInstance(rs.getString("currency")));

    private static final RowMapper<LockedBalance> LOCKED = (rs, row) -> new LockedBalance(
            ACCOUNT.mapRow(rs, row),
            rs.getLong("balance"),
            rs.getLong("version"),
            rs.getInt("normal_sign"),
            (Long) rs.getObject("holder_floor"),
            rs.getTimestamp("closed_at") != null);

    private final JdbcClient jdbc;

    LedgerRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Account insertAccount(String code, String name, AccountType type, Currency currency) {
        long id = jdbc.sql("""
                        INSERT INTO account (code, name, type, currency)
                        VALUES (:code, :name, :type, :currency)
                        RETURNING id
                        """)
                .param("code", code)
                .param("name", name)
                .param("type", type.name())
                .param("currency", currency.getCurrencyCode())
                .query(Long.class)
                .single();
        return new Account(new AccountId(id), code, name, type, currency);
    }

    /** Waits for another transaction that is creating the same account, and does nothing if it commits. */
    void insertAccountIfAbsent(String code, String name, AccountType type, Currency currency) {
        jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES (?, ?, ?, ?) ON CONFLICT (code) DO NOTHING")
                .params(code, name, type.name(), currency.getCurrencyCode())
                .update();
    }

    Optional<Account> findAccount(AccountId id) {
        return jdbc.sql("SELECT id, code, name, type, currency FROM account WHERE id = ?")
                .param(id.value())
                .query(ACCOUNT)
                .optional();
    }

    Optional<Account> findAccountByCode(String code) {
        return jdbc.sql("SELECT id, code, name, type, currency FROM account WHERE code = ?")
                .param(code)
                .query(ACCOUNT)
                .optional();
    }

    Optional<LockedBalance> findBalance(AccountId id) {
        return jdbc.sql("""
                        SELECT a.id, a.code, a.name, a.type, a.currency, b.balance, b.version, b.normal_sign, b.holder_floor, b.closed_at
                          FROM account a
                          JOIN account_balance b ON b.account_id = a.id
                         WHERE a.id = ?
                        """)
                .param(id.value())
                .query(LOCKED)
                .optional();
    }

    /**
     * Locks the balance rows of the given accounts, always in ascending account id order so that
     * two transactions touching the same accounts cannot deadlock by locking them in opposite orders.
     */
    List<LockedBalance> lockBalances(Collection<AccountId> ids) {
        Long[] sorted = ids.stream().map(AccountId::value).distinct().sorted().toArray(Long[]::new);
        return jdbc.sql("""
                        SELECT a.id, a.code, a.name, a.type, a.currency, b.balance, b.version, b.normal_sign, b.holder_floor, b.closed_at
                          FROM account_balance b
                          JOIN account a ON a.id = b.account_id
                         WHERE b.account_id = ANY(:ids)
                         ORDER BY b.account_id
                           FOR UPDATE OF b
                        """)
                .param("ids", sorted)
                .query(LOCKED)
                .list();
    }

    /** Going back to the savepoint gives the row back and restores the connection's own lock timeout. */
    void awaitUnlocked(AccountId id, Duration longest) {
        jdbc.sql("SAVEPOINT await_unlocked; SET LOCAL lock_timeout = '" + longest.toMillis() + "ms'").update();
        jdbc.sql("SELECT 1 FROM account_balance WHERE account_id = ? FOR UPDATE").param(id.value()).query(Integer.class).optional();
        jdbc.sql("ROLLBACK TO SAVEPOINT await_unlocked").update();
    }

    long insertJournalEntry(JournalEntryRequest request) {
        return jdbc.sql("""
                        INSERT INTO journal_entry (entry_type, reference, description, currency)
                        VALUES (:type, :reference, :description, :currency)
                        RETURNING id
                        """)
                .param("type", request.entryType())
                .param("reference", request.reference())
                .param("description", request.description())
                .param("currency", request.currency().getCurrencyCode())
                .query(Long.class)
                .single();
    }

    void insertPosting(long entryId, PostingLine line) {
        jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, ?)")
                .params(entryId, line.accountId().value(), line.amount())
                .update();
    }

    void applyToBalance(AccountId id, long delta) {
        jdbc.sql("""
                        UPDATE account_balance
                           SET balance = balance + :delta, version = version + 1, updated_at = now()
                         WHERE account_id = :id
                        """)
                .param("delta", delta)
                .param("id", id.value())
                .update();
    }

    /** Recomputes balances from postings and returns every account whose cached balance differs (L4). */
    List<BalanceMismatch> findBalanceMismatches() {
        return jdbc.sql("""
                        SELECT b.account_id, b.balance AS cached, coalesce(p.total, 0) AS derived
                          FROM account_balance b
                          LEFT JOIN (SELECT account_id, sum(amount) AS total FROM posting GROUP BY account_id) p
                                 ON p.account_id = b.account_id
                         WHERE b.balance <> coalesce(p.total, 0)
                         ORDER BY b.account_id
                        """)
                .query((rs, row) -> new BalanceMismatch(
                        new AccountId(rs.getLong("account_id")), rs.getLong("cached"), rs.getLong("derived")))
                .list();
    }

    void setHolderFloor(AccountId id, long holderFloor) {
        jdbc.sql("UPDATE account_balance SET holder_floor = ? WHERE account_id = ?")
                .params(holderFloor, id.value())
                .update();
    }

    void close(AccountId id) {
        jdbc.sql("UPDATE account_balance SET closed_at = now() WHERE account_id = ?").param(id.value()).update();
    }

    record LockedBalance(Account account, long balance, long version, int normalSign, Long holderFloor, boolean closed) {

        /** Whether applying {@code delta} (ledger sign) keeps the holder-view balance at or above the floor. */
        boolean allows(long delta) {
            return holderFloor == null || Math.multiplyExact(Math.addExact(balance, delta), normalSign) >= holderFloor;
        }
    }
}
