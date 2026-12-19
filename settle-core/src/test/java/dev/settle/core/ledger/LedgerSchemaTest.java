package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Table-level constraints from V2, exercised with raw SQL so the database alone is tested. */
@IntegrationTest
class LedgerSchemaTest {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Test
    void acceptsAValidAccountAndBalancedEntry() {
        long a = SqlFixtures.account(jdbc, "ASSET", "ZAR");
        long b = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");

        long entry = tx.execute(status -> {
            long id = SqlFixtures.entry(jdbc, "ZAR");
            SqlFixtures.posting(jdbc, id, a, 500);
            SqlFixtures.posting(jdbc, id, b, -500);
            return id;
        });

        Long sum = jdbc.sql("SELECT sum(amount) FROM posting WHERE journal_entry_id = ?")
                .param(entry).query(Long.class).single();
        assertThat(sum).isZero();
    }

    @Test
    void rejectsUnknownAccountType() {
        assertThatThrownBy(() -> SqlFixtures.account(jdbc, "CASH", "ZAR"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsMalformedCurrency() {
        assertThatThrownBy(() -> SqlFixtures.account(jdbc, "ASSET", "zar"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsDuplicateAccountCode() {
        jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES ('DUP', 'x', 'ASSET', 'ZAR')").update();
        assertThatThrownBy(() -> jdbc.sql(
                        "INSERT INTO account (code, name, type, currency) VALUES ('DUP', 'y', 'ASSET', 'ZAR')")
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsZeroAmountPosting() {
        long a = SqlFixtures.account(jdbc, "ASSET", "ZAR");
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    long id = SqlFixtures.entry(jdbc, "ZAR");
                    SqlFixtures.posting(jdbc, id, a, 0);
                }))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void rejectsPostingToMissingAccount() {
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    long id = SqlFixtures.entry(jdbc, "ZAR");
                    SqlFixtures.posting(jdbc, id, Long.MAX_VALUE, 100);
                }))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
