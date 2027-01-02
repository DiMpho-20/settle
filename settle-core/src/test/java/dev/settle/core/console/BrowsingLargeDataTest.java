package dev.settle.core.console;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.support.IsolatedDatabase;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Lists in a database with 60,000 payments, of which one customer made half. Many of them were made at
 * the same moment, which is where a list can lose or repeat rows.
 */
class BrowsingLargeDataTest {

    static final int PAYMENTS = 60_000;
    static IsolatedDatabase database;
    static JdbcClient jdbc;
    static long busy;
    static long other;

    @BeforeAll
    static void fill() {
        database = IsolatedDatabase.create(2);
        jdbc = database.jdbc();
        busy = account("CUST-BUSY");
        other = account("CUST-OTHER");
        long quiet = account("CUST-QUIET");
        jdbc.sql("""
                        INSERT INTO payment (id, state, payer_account_id, payee_account_id, amount, currency, reference, created_at)
                        SELECT gen_random_uuid(), 'RECEIVED', CASE WHEN n % 2 = 0 THEN ? ELSE ? END, ?, 1, 'ZAR', 'order ' || n,
                               TIMESTAMPTZ '2026-01-01 00:00Z' + (n / 50) * interval '1 minute'
                          FROM generate_series(1, ?) n
                        """).params(busy, quiet, other, PAYMENTS).update();
        jdbc.sql("""
                        WITH entry AS (INSERT INTO journal_entry (entry_type, reference, currency)
                                       SELECT 'ON_US_TRANSFER', 'payment:' || id, 'ZAR' FROM payment WHERE payer_account_id = ? ORDER BY created_at
                                       RETURNING id)
                        INSERT INTO posting (journal_entry_id, account_id, amount)
                        SELECT id, unnest(ARRAY[CAST(:busy AS bigint), CAST(:other AS bigint)]), unnest(ARRAY[1, -1]) FROM entry
                        """.replace("= ?", "= :busy")).param("busy", busy).param("other", other).update();
        database.analyze();
    }

    @AfterAll
    static void close() {
        database.close();
    }

    @Test
    void readingToTheEndFindsEveryPaymentOnce() {
        PaymentBrowser browser = new PaymentBrowser(jdbc);
        Set<UUID> seen = new HashSet<>();
        int rows = 0;
        String cursor = null;
        do {
            Page<PaymentBrowser.Listed> page = browser.find(filter(busy, null), cursor, Page.MAX_SIZE);
            page.items().forEach(payment -> seen.add(payment.id()));
            rows += page.items().size();
            cursor = page.next();
        } while (cursor != null);
        assertThat(rows).isEqualTo(PAYMENTS / 2);
        assertThat(seen).hasSize(PAYMENTS / 2);
    }

    @Test
    void theOldestMovementHasTheRightBalanceAndSoHasTheNewest() {
        AccountBook book = new AccountBook(jdbc);
        List<AccountBook.Line> newest = book.statement(busy, null, null, null, 2).items();
        assertThat(newest).extracting(AccountBook.Line::balanceAfter).containsExactly("-300.00", "-299.99");
        long third = jdbc.sql("SELECT id FROM posting WHERE account_id = ? ORDER BY id OFFSET 2 LIMIT 1").param(busy).query(Long.class).single();
        assertThat(book.statement(busy, null, null, Page.number(third), 5).items()).extracting(AccountBook.Line::balanceAfter)
                .containsExactly("-0.02", "-0.01");
    }

    /** Every filter has an index that finds its rows, and the plain lists come out of one in order. */
    @Test
    void everyListHasItsIndex() {
        String order = " ORDER BY created_at DESC, id DESC LIMIT 26";
        assertThat(plan("SELECT * FROM payment" + order)).contains("payment_created_idx").doesNotContain("Sort", "Seq Scan");
        assertThat(plan("SELECT * FROM payment WHERE state = ANY('{COMPLETED}')" + order)).contains("payment_state_idx").doesNotContain("Seq Scan");
        assertThat(plan("SELECT * FROM payment WHERE payer_account_id = " + busy + " AND (created_at, id) < ('2026-01-05', '" + UUID.randomUUID() + "')" + order))
                .contains("payment_payer_created_idx").doesNotContain("Sort", "Seq Scan");
        assertThat(plan("SELECT * FROM payment WHERE payee_account_id = " + busy + order)).contains("payment_payee_idx").doesNotContain("Seq Scan");
        assertThat(plan("SELECT * FROM payment WHERE creditor_agent = 'SIMA'" + order)).contains("payment_creditor_agent_idx").doesNotContain("Seq Scan");
        assertThat(plan("SELECT * FROM payment WHERE lower(reference) LIKE 'order 1234%'")).contains("payment_reference_idx").doesNotContain("Seq Scan");
        assertThat(plan("SELECT id, sum(amount) OVER (ORDER BY id DESC) FROM posting WHERE account_id = " + busy + " AND id >= 1000"))
                .contains("posting_account_amount_idx").doesNotContain("Seq Scan");
    }

    /** Everybody who looks around asks for it every few seconds. */
    @Test
    void theOverviewReadsOnlyWhatIsRecentOrOpen() {
        assertThat(plan(OverviewConsole.OWED)).doesNotContain("Seq Scan on payment");
        assertThat(plan("SELECT state, count(*) FROM payment WHERE created_at > TIMESTAMPTZ '2026-01-01 19:50Z' GROUP BY state")).doesNotContain("Seq Scan");
        assertThat(plan("SELECT currency, sum(amount) FROM payment WHERE next_check_at IS NOT NULL GROUP BY currency")).doesNotContain("Seq Scan");
    }

    /** A-16. The failure lab asks for it after each run, so it must not become slower with every payment ever made. */
    @Test
    void checkingOnePaymentDoesNotReadAllOfThem() {
        InvariantChecker checker = new InvariantChecker(jdbc);
        UUID payment = jdbc.sql("""
                SELECT p.id FROM payment p WHERE payer_account_id = (SELECT id FROM account WHERE code = 'CUST-QUIET') LIMIT 1
                """).query(UUID.class).single();
        checker.check(payment);
        long started = System.nanoTime();
        checker.check(payment);
        long one = System.nanoTime() - started;
        started = System.nanoTime();
        checker.check();
        long all = System.nanoTime() - started;
        System.out.printf("Invariant checks with %,d payments: one payment %d ms, everything %d ms%n", PAYMENTS, one / 1_000_000, all / 1_000_000);
        assertThat(one).isLessThan(all / 3);
    }

    private static PaymentBrowser.Filter filter(Long payer, Set<PaymentState> states) {
        return new PaymentBrowser.Filter(states, null, null, payer, null, null, null, null, false);
    }

    private static String plan(String sql) {
        return String.join("\n", jdbc.sql("EXPLAIN " + sql).query(String.class).list());
    }

    private static long account(String code) {
        return jdbc.sql("INSERT INTO account (code, name, type, currency) VALUES (?, ?, 'LIABILITY', 'ZAR') RETURNING id").params(code, code)
                .query(Long.class).single();
    }
}
