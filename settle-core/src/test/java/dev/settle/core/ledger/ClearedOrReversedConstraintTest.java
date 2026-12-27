package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.support.IsolatedDatabase;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Invariant P1 in the database itself: a payment is cleared or reversed, never both, whatever the code does. */
class ClearedOrReversedConstraintTest {

    static IsolatedDatabase database;
    static JdbcClient jdbc;
    static TransactionTemplate tx;

    String payment;

    @BeforeAll
    static void createDatabase() {
        database = IsolatedDatabase.create(3);
        jdbc = database.jdbc();
        tx = new TransactionTemplate(new DataSourceTransactionManager(database.dataSource()));
    }

    @AfterAll
    static void close() {
        database.close();
    }

    @BeforeEach
    void newPayment() {
        payment = "payment:" + UUID.randomUUID();
    }

    @Test
    void aClearedPaymentCannotBeReversedOrTheOtherWayRound() {
        post("PAYMENT_ACCEPTED", payment);
        post("PAYMENT_CLEARED", payment);
        assertThatThrownBy(() -> post("PAYMENT_REVERSED", payment)).isInstanceOf(DuplicateKeyException.class);

        String other = "payment:" + UUID.randomUUID();
        post("PAYMENT_REVERSED", other);
        assertThatThrownBy(() -> post("PAYMENT_CLEARED", other)).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void ofTwoSimultaneousTransactionsOnlyOneSucceeds() throws Exception {
        CountDownLatch cleared = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        CompletableFuture<Void> clearing = CompletableFuture.runAsync(() -> tx.executeWithoutResult(status -> {
            insert("PAYMENT_CLEARED", payment);
            cleared.countDown();
            await(commit);
        }));
        await(cleared);
        CompletableFuture<Void> reversing = CompletableFuture.runAsync(() -> post("PAYMENT_REVERSED", payment));
        TimeUnit.MILLISECONDS.sleep(200);
        boolean waited = !reversing.isDone();
        commit.countDown();

        clearing.get(10, TimeUnit.SECONDS);
        assertThatThrownBy(reversing::join).isInstanceOf(CompletionException.class).hasCauseInstanceOf(DuplicateKeyException.class);
        assertThat(waited).as("the second waits to see whether the first commits").isTrue();
        assertThat(jdbc.sql("SELECT entry_type FROM journal_entry WHERE reference = ?").param(payment).query(String.class).list())
                .containsExactly("PAYMENT_CLEARED");
    }

    private static void post(String type, String reference) {
        tx.executeWithoutResult(status -> insert(type, reference));
    }

    private static void insert(String type, String reference) {
        long a = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");
        long b = SqlFixtures.account(jdbc, "LIABILITY", "ZAR");
        long entry = jdbc.sql("INSERT INTO journal_entry (entry_type, currency, reference) VALUES (?, 'ZAR', ?) RETURNING id")
                .params(type, reference).query(Long.class).single();
        SqlFixtures.posting(jdbc, entry, a, 100);
        SqlFixtures.posting(jdbc, entry, b, -100);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
