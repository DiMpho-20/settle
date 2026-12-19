package dev.settle.core.invariants;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.PostgresTestcontainer;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Proves the checker detects violations. The database normally makes these states impossible,
 * so each test disables triggers inside a transaction on an owner connection
 * ({@code session_replication_role = replica}), plants a violation, runs the checker on the same
 * connection, and rolls everything back.
 */
@IntegrationTest
class InvariantCheckerTest {

    @Autowired
    InvariantChecker liveChecker;

    @Test
    void cleanDatabaseHasNoViolations() {
        assertThat(liveChecker.check()).isEmpty();
    }

    @Test
    void detectsUnbalancedEntry() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            long b = account(jdbc, "ZAR");
            long entry = entry(jdbc, "ZAR");
            posting(jdbc, entry, a, 100, true);
            posting(jdbc, entry, b, -90, true);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L1");
    }

    @Test
    void detectsSinglePostingEntry() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            posting(jdbc, entry(jdbc, "ZAR"), a, 100, false);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L1");
    }

    @Test
    void detectsCrossCurrencyPosting() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long zar = account(jdbc, "ZAR");
            long usd = account(jdbc, "USD");
            long entry = entry(jdbc, "ZAR");
            posting(jdbc, entry, zar, 100, true);
            posting(jdbc, entry, usd, -100, true);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L2");
    }

    @Test
    void detectsStaleCachedBalance() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            long b = account(jdbc, "ZAR");
            long entry = entry(jdbc, "ZAR");
            posting(jdbc, entry, a, 100, true);
            posting(jdbc, entry, b, -100, false); // balance of b not updated
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L4", "L5");
    }

    @Test
    void detectsBalanceBelowFloor() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long a = account(jdbc, "ZAR");
            long b = account(jdbc, "ZAR");
            jdbc.sql("UPDATE account_balance SET holder_floor = 0 WHERE account_id = ?").param(a).update();
            long entry = entry(jdbc, "ZAR");
            // Cached balance left alone (the CHECK constraint would block it), postings overdraw.
            posting(jdbc, entry, a, -100, false);
            posting(jdbc, entry, b, 100, false);
        });
        assertThat(violations).extracting(Violation::invariantId).contains("L6");
    }

    @Test
    void detectsAccountWithoutBalanceRow() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> jdbc.sql("""
                INSERT INTO account (code, name, type, currency) VALUES (?, 'no balance', 'ASSET', 'ZAR')
                """).param("NB-" + UUID.randomUUID()).update());
        assertThat(violations).extracting(Violation::description).contains("account has no cached balance row");
    }

    @Test
    void detectsPaymentStateThatDoesNotMatchItsEntries() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long payer = account(jdbc, "ZAR");
            long transit = account(jdbc, "ZAR");
            UUID payment = payment(jdbc, "CLEARED", payer, transit, 100);
            paymentEntry(jdbc, payment, "PAYMENT_ACCEPTED", payer, transit, 100);
        });
        assertThat(violations).filteredOn(v -> v.invariantId().equals("P4"))
                .extracting(Violation::detail).anyMatch(d -> d.contains("is CLEARED with entries [PAYMENT_ACCEPTED]"));
    }

    @Test
    void detectsPaymentBothClearedAndReversed() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long payer = account(jdbc, "ZAR");
            long transit = account(jdbc, "ZAR");
            UUID payment = payment(jdbc, "CLEARED", payer, transit, 100);
            paymentEntry(jdbc, payment, "PAYMENT_ACCEPTED", payer, transit, 100);
            paymentEntry(jdbc, payment, "PAYMENT_CLEARED", transit, payer, 100);
            paymentEntry(jdbc, payment, "PAYMENT_REVERSED", transit, payer, 100);
        });
        assertThat(violations).extracting(Violation::description).contains("payment was both cleared and reversed");
    }

    @Test
    void detectsPaymentEntryWithTheWrongAmount() throws Exception {
        List<Violation> violations = withPlantedState(jdbc -> {
            long payer = account(jdbc, "ZAR");
            long payee = account(jdbc, "ZAR");
            UUID payment = payment(jdbc, "ACCEPTED", payer, payee, 100);
            paymentEntry(jdbc, payment, "PAYMENT_ACCEPTED", payer, payee, 99);
        });
        assertThat(violations).extracting(Violation::description)
                .contains("payment entry moves a different amount from the payment");
    }

    @Test
    void detectsEntryForAMissingPayment() throws Exception {
        List<Violation> violations = withPlantedState(jdbc ->
                paymentEntry(jdbc, UUID.randomUUID(), "ON_US_TRANSFER", account(jdbc, "ZAR"), account(jdbc, "ZAR"), 5));
        assertThat(violations).extracting(Violation::description)
                .contains("ledger entry references a payment that does not exist");
    }

    private interface Plant {
        void apply(JdbcClient jdbc) throws Exception;
    }

    private static List<Violation> withPlantedState(Plant plant) throws Exception {
        try (Connection connection = PostgresTestcontainer.ownerConnection()) {
            try {
                JdbcClient jdbc = JdbcClient.create(new SingleConnectionDataSource(connection, true));
                jdbc.sql("SET LOCAL session_replication_role = replica").update();
                plant.apply(jdbc);
                return new InvariantChecker(jdbc).check();
            } finally {
                connection.rollback();
            }
        }
    }

    private static long account(JdbcClient jdbc, String currency) {
        long id = jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES (?, 'x', 'ASSET', ?) RETURNING id")
                .params("IC-" + UUID.randomUUID(), currency).query(Long.class).single();
        // Triggers are disabled in these tests, so create the balance row the trigger normally would.
        jdbc.sql("INSERT INTO account_balance (account_id, normal_sign) VALUES (?, 1)").param(id).update();
        return id;
    }

    private static long entry(JdbcClient jdbc, String currency) {
        return jdbc.sql("INSERT INTO journal_entry (entry_type, currency) VALUES ('TEST', ?) RETURNING id")
                .param(currency).query(Long.class).single();
    }

    private static UUID payment(JdbcClient jdbc, String state, long payer, long payee, long amount) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO payment (id, state, payer_account_id, payee_account_id, amount, currency)
                        VALUES (?, ?, ?, ?, ?, 'ZAR')
                        """)
                .params(id, state, payer, payee, amount).update();
        return id;
    }

    /** A balanced entry for the payment: debit {@code debit}, credit {@code credit}. */
    private static void paymentEntry(JdbcClient jdbc, UUID payment, String type, long debit, long credit, long amount) {
        long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES (?, 'ZAR', ?) RETURNING id")
                .params(type, "payment:" + payment).query(Long.class).single();
        posting(jdbc, entry, debit, amount, true);
        posting(jdbc, entry, credit, -amount, true);
    }

    private static void posting(JdbcClient jdbc, long entry, long account, long amount, boolean updateBalance) {
        jdbc.sql("INSERT INTO posting (journal_entry_id, account_id, amount) VALUES (?, ?, ?)")
                .params(entry, account, amount).update();
        if (updateBalance) {
            jdbc.sql("UPDATE account_balance SET balance = balance + ? WHERE account_id = ?")
                    .params(amount, account).update();
        }
    }
}
