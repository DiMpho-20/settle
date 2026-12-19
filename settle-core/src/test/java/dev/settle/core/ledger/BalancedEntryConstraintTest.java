package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Invariant L1, enforced by the database at commit. Uses raw SQL to bypass the ledger API. */
@IntegrationTest
class BalancedEntryConstraintTest {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Test
    void unbalancedEntryIsRejectedAtCommit() {
        long a = SqlFixtures.account(jdbc, "ASSET", "ZAR");
        long b = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");
        long before = entryCount();

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    long id = SqlFixtures.entry(jdbc, "ZAR");
                    SqlFixtures.posting(jdbc, id, a, 500);
                    SqlFixtures.posting(jdbc, id, b, -499);
                }))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("unbalanced");

        assertThat(entryCount()).isEqualTo(before);
    }

    @Test
    void singlePostingEntryIsRejected() {
        long a = SqlFixtures.account(jdbc, "ASSET", "ZAR");

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    long id = SqlFixtures.entry(jdbc, "ZAR");
                    SqlFixtures.posting(jdbc, id, a, 500);
                }))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("at least 2");
    }

    @Test
    void entryWithNoPostingsIsRejected() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> SqlFixtures.entry(jdbc, "ZAR")))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("at least 2");
    }

    @Test
    void autocommittedPostingsCannotBuildAnEntryOneRowAtATime() {
        long a = SqlFixtures.account(jdbc, "ASSET", "ZAR");
        long id = tx.execute(status -> {
            long entry = SqlFixtures.entry(jdbc, "ZAR");
            SqlFixtures.posting(jdbc, entry, a, 100);
            SqlFixtures.posting(jdbc, entry, a, -100);
            return entry;
        });

        // Adding a third posting later, in its own transaction, unbalances the entry and must fail.
        assertThatThrownBy(() -> SqlFixtures.posting(jdbc, id, a, 1))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void balancedMultiPostingEntryIsAccepted() {
        long a = SqlFixtures.account(jdbc, "ASSET", "ZAR");
        long b = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");
        long c = SqlFixtures.account(jdbc, "INCOME", "ZAR");

        tx.executeWithoutResult(status -> {
            long id = SqlFixtures.entry(jdbc, "ZAR");
            SqlFixtures.posting(jdbc, id, a, 1_000);
            SqlFixtures.posting(jdbc, id, b, -990);
            SqlFixtures.posting(jdbc, id, c, -10);
        });
    }

    private long entryCount() {
        return jdbc.sql("SELECT count(*) FROM journal_entry").query(Long.class).single();
    }
}
