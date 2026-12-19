package dev.settle.core.ledger;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Raw-SQL helpers that bypass the ledger API, for testing database-level rules directly. */
final class SqlFixtures {

    private SqlFixtures() {}

    static long account(JdbcClient jdbc, String type, String currency) {
        long id = jdbc.sql("""
                        INSERT INTO account (code, name, type, currency)
                        VALUES (:code, 'test account', :type, :currency)
                        RETURNING id
                        """)
                .param("code", "T-" + UUID.randomUUID())
                .param("type", type)
                .param("currency", currency)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO account_balance (account_id) VALUES (?)").param(id).update();
        return id;
    }

    static long entry(JdbcClient jdbc, String currency) {
        return jdbc.sql("INSERT INTO journal_entry (entry_type, currency) VALUES ('TEST', ?) RETURNING id")
                .param(currency)
                .query(Long.class)
                .single();
    }

    static void posting(JdbcClient jdbc, long entryId, long accountId, long amount) {
        jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, ?)")
                .params(entryId, accountId, amount)
                .update();
        // Keep the cached balance consistent (L4) so the invariant checker stays green.
        jdbc.sql("UPDATE account_balance SET balance = balance + ?, version = version + 1 WHERE account_id = ?")
                .params(amount, accountId)
                .update();
    }
}
