package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Invariant L3: journal entries and postings can never be updated, deleted or truncated. */
@IntegrationTest
class AppendOnlyLedgerTest {

    @Autowired
    JdbcClient appJdbc;

    @Autowired
    TransactionTemplate tx;

    final JdbcClient ownerJdbc = PostgresTestcontainer.ownerJdbcClient();

    long entryId;

    @BeforeEach
    void postOneEntry() {
        long a = SqlFixtures.account(appJdbc, "ASSET", "ZAR");
        long b = SqlFixtures.account(appJdbc, "LIABILITY", "ZAR");
        entryId = tx.execute(status -> {
            long id = SqlFixtures.entry(appJdbc, "ZAR");
            SqlFixtures.posting(appJdbc, id, a, 700);
            SqlFixtures.posting(appJdbc, id, b, -700);
            return id;
        });
    }

    @Test
    void applicationRoleRunsAsSettleApp() {
        assertThat(appJdbc.sql("SELECT current_user").query(String.class).single()).isEqualTo("settle_app");
    }

    @Test
    void applicationRoleCannotUpdateOrDeletePostings() {
        assertPermissionDenied(appJdbc, "UPDATE posting SET amount = amount * 2 WHERE journal_entry_id = " + entryId);
        assertPermissionDenied(appJdbc, "DELETE FROM posting WHERE journal_entry_id = " + entryId);
        assertPermissionDenied(appJdbc, "TRUNCATE posting");
    }

    @Test
    void applicationRoleCannotUpdateOrDeleteJournalEntries() {
        assertPermissionDenied(appJdbc, "UPDATE journal_entry SET description = 'edited' WHERE id = " + entryId);
        assertPermissionDenied(appJdbc, "DELETE FROM journal_entry WHERE id = " + entryId);
    }

    @Test
    void evenTheOwnerIsBlockedByTriggers() {
        assertAppendOnly(ownerJdbc, "UPDATE posting SET amount = amount * 2 WHERE journal_entry_id = " + entryId);
        assertAppendOnly(ownerJdbc, "DELETE FROM posting WHERE journal_entry_id = " + entryId);
        assertAppendOnly(ownerJdbc, "UPDATE journal_entry SET description = 'edited' WHERE id = " + entryId);
        assertAppendOnly(ownerJdbc, "DELETE FROM journal_entry WHERE id = " + entryId);
        assertAppendOnly(ownerJdbc, "TRUNCATE posting, journal_entry CASCADE");
    }

    @Test
    void aCommittedEntryTakesNoMorePostings() {
        for (JdbcClient role : List.of(appJdbc, ownerJdbc)) {
            // Balanced, so that only the rule about closed entries can refuse them.
            assertThatThrownBy(() -> role.sql("""
                            INSERT INTO posting (journal_entry_id, account_id, amount)
                            SELECT journal_entry_id, account_id, amount FROM posting WHERE journal_entry_id = ?
                            """).param(entryId).update())
                    .isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("closed");
        }
        assertThat(sumOfAbsoluteAmounts()).isEqualTo(1_400);
    }

    @Test
    void anEntryCanBeWrittenAcrossSavepoints() {
        tx.executeWithoutResult(status -> {
            Object savepoint = status.createSavepoint();
            long id = SqlFixtures.entry(appJdbc, "ZAR");
            status.releaseSavepoint(savepoint);
            SqlFixtures.posting(appJdbc, id, SqlFixtures.account(appJdbc, "ASSET", "ZAR"), 5);
            SqlFixtures.posting(appJdbc, id, SqlFixtures.account(appJdbc, "ASSET", "ZAR"), -5);
        });
    }

    @Test
    void historyIsUnchangedAfterRejectedMutations() {
        Long before = sumOfAbsoluteAmounts();
        try {
            ownerJdbc.sql("UPDATE posting SET amount = amount * 2 WHERE journal_entry_id = " + entryId).update();
        } catch (DataAccessException expected) {
            // rejected
        }
        assertThat(sumOfAbsoluteAmounts()).isEqualTo(before);
    }

    private Long sumOfAbsoluteAmounts() {
        return appJdbc.sql("SELECT sum(abs(amount)) FROM posting WHERE journal_entry_id = ?")
                .param(entryId).query(Long.class).single();
    }

    private static void assertPermissionDenied(JdbcClient jdbc, String sql) {
        assertThatThrownBy(() -> jdbc.sql(sql).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("permission denied");
    }

    private static void assertAppendOnly(JdbcClient jdbc, String sql) {
        assertThatThrownBy(() -> jdbc.sql(sql).update())
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append only");
    }
}
