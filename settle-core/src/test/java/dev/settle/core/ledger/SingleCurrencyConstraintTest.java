package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** Invariant L2: no cross-currency postings until FX exists. */
@IntegrationTest
class SingleCurrencyConstraintTest {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Test
    void mixedCurrencyEntryIsRejected() {
        long zar = SqlFixtures.account(jdbc, "ASSET", "ZAR");
        long usd = SqlFixtures.account(jdbc, "LIABILITY", "USD");

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    long id = SqlFixtures.entry(jdbc, "ZAR");
                    SqlFixtures.posting(jdbc, id, zar, 100);
                    SqlFixtures.posting(jdbc, id, usd, -100);
                }))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("does not match");
    }

    @Test
    void postingInCurrencyOtherThanEntryIsRejected() {
        long usdA = SqlFixtures.account(jdbc, "ASSET", "USD");
        long usdB = SqlFixtures.account(jdbc, "LIABILITY", "USD");

        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
                    long id = SqlFixtures.entry(jdbc, "ZAR");
                    SqlFixtures.posting(jdbc, id, usdA, 100);
                    SqlFixtures.posting(jdbc, id, usdB, -100);
                }))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void sameCurrencyEntryIsAccepted() {
        long a = SqlFixtures.account(jdbc, "ASSET", "USD");
        long b = SqlFixtures.account(jdbc, "LIABILITY", "USD");

        tx.executeWithoutResult(status -> {
            long id = SqlFixtures.entry(jdbc, "USD");
            SqlFixtures.posting(jdbc, id, a, 100);
            SqlFixtures.posting(jdbc, id, b, -100);
        });
    }
}
