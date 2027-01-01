package dev.settle.core.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.invariants.Violation;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.Money;
import dev.settle.core.ledger.PostingResult;
import dev.settle.core.support.IsolatedDatabase;
import java.util.Currency;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Many concurrent transfers draining one "hot" account. Each test runs in its own database
 * because the naive implementation corrupts data that the append-only ledger cannot clean up.
 *
 * <p>The same scenarios run against Settle's ledger and against {@link NaiveTransferService};
 * the naive version must fail them, which proves the tests can detect the bugs (L4, L6).
 */
class HotAccountConcurrencyTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final int THREADS = 50;

    IsolatedDatabase db;
    Ledger ledger;
    Account funding;

    @BeforeEach
    void setUp() {
        db = IsolatedDatabase.create(THREADS + 5);
        ledger = Ledger.forDataSource(db.dataSource());
        funding = ledger.openAccount("FUNDING", "Simulation funding", AccountType.EQUITY, ZAR);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    void settleLosesNoUpdatesOnAHotAccount() throws Exception {
        Account payer = customer("PAYER", null, 1_000_000);
        Account payee = customer("PAYEE", null, 0);
        TransferService service = new LedgerTransferService(ledger, ZAR);

        var outcome = ConcurrentRunner.run(THREADS, i -> service.transfer(payer.id(), payee.id(), 100));

        assertThat(outcome.failures()).isEmpty();
        assertThat(holder(payer)).isEqualTo(1_000_000 - THREADS * 100);
        assertThat(holder(payee)).isEqualTo(THREADS * 100);
        assertThat(violations()).isEmpty();
    }

    @Test
    void naiveImplementationLosesUpdates() throws Exception {
        Account payer = customer("PAYER", null, 1_000_000);
        Account payee = customer("PAYEE", null, 0);
        db.leaveBalancesToTheCaller();
        TransferService naive = new NaiveTransferService(db.dataSource(), 20);

        ConcurrentRunner.run(THREADS, i -> naive.transfer(payer.id(), payee.id(), 100));

        assertThat(violations())
                .as("the naive read-modify-write must be caught by the invariant checker")
                .extracting(Violation::invariantId)
                .contains("L4");
    }

    @Test
    void settleNeverOverdrawsUnderContention() throws Exception {
        Account payer = customer("PAYER", Money.of(0, ZAR), 10_000);
        Account payee = customer("PAYEE", null, 0);
        TransferService service = new LedgerTransferService(ledger, ZAR);

        var outcome = ConcurrentRunner.run(THREADS, i -> service.transfer(payer.id(), payee.id(), 300));

        // 10_000 / 300 = 33 transfers fit; the other 17 must be rejected, not partially applied.
        assertThat(outcome.succeeded()).isEqualTo(33);
        assertThat(outcome.failures()).hasSize(17).allSatisfy(f -> assertThat(f)
                .isInstanceOfSatisfying(LedgerException.class,
                        e -> assertThat(e.reason()).isEqualTo(LedgerException.Reason.INSUFFICIENT_FUNDS)));
        assertThat(holder(payer)).isEqualTo(100);
        assertThat(holder(payee)).isEqualTo(9_900);
        assertThat(violations()).isEmpty();
    }

    /**
     * The check for enough money must see what the others before it took. If it does not, the
     * database's floor still protects the money, but the caller gets an error instead of an answer.
     */
    @Test
    void whoeverComesTooLateIsAnsweredAndNotFailed() throws Exception {
        Account payer = customer("PAYER", Money.of(0, ZAR), 10_000);
        Account payee = customer("PAYEE", null, 0);
        var rejected = new AtomicInteger();

        var outcome = ConcurrentRunner.run(THREADS, i -> {
            PostingResult result = ledger.tryPost(JournalEntryRequest.builder("TRANSFER", ZAR)
                    .debit(payer.id(), 300).credit(payee.id(), 300).build());
            if (result instanceof PostingResult.Rejected) {
                rejected.incrementAndGet();
            }
        });

        assertThat(outcome.failures()).isEmpty();
        assertThat(rejected).hasValue(17);
        assertThat(holder(payer)).isEqualTo(100);
    }

    @Test
    void naiveImplementationOverdraws() throws Exception {
        Account payer = customer("PAYER", Money.of(0, ZAR), 10_000);
        Account payee = customer("PAYEE", null, 0);
        db.leaveBalancesToTheCaller();
        TransferService naive = new NaiveTransferService(db.dataSource(), 20);

        ConcurrentRunner.run(THREADS, i -> naive.transfer(payer.id(), payee.id(), 300));

        assertThat(violations())
                .as("concurrent naive transfers each see enough funds and together overdraw")
                .extracting(Violation::invariantId)
                .contains("L6");
    }

    private Account customer(String code, Money floor, long openingBalance) {
        Account account = ledger.openAccount(code, code, AccountType.LIABILITY, ZAR, floor);
        if (openingBalance > 0) {
            ledger.post(JournalEntryRequest.builder("DEPOSIT", ZAR)
                    .debit(funding.id(), openingBalance)
                    .credit(account.id(), openingBalance)
                    .build());
        }
        return account;
    }

    private long holder(Account account) {
        return ledger.balance(account.id()).holderAmount().minorUnits();
    }

    private List<Violation> violations() {
        return new InvariantChecker(db.jdbc()).check();
    }
}
