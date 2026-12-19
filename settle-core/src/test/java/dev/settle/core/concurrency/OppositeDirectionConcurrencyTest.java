package dev.settle.core.concurrency;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.Money;
import dev.settle.core.support.IsolatedDatabase;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Transfers in both directions between the same accounts at once: the classic deadlock setup.
 * Ascending-id lock ordering means the transactions queue instead of deadlocking.
 */
class OppositeDirectionConcurrencyTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final int THREADS = 60;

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
    void transfersBothWaysBetweenTwoAccountsDoNotDeadlockOrLoseMoney() throws Exception {
        Account a = customer("A", 100_000);
        Account b = customer("B", 100_000);
        TransferService service = new LedgerTransferService(ledger, ZAR);

        var outcome = ConcurrentRunner.run(THREADS, i -> {
            if (i % 2 == 0) {
                service.transfer(a.id(), b.id(), 70);
            } else {
                service.transfer(b.id(), a.id(), 30);
            }
        });

        assertThat(outcome.failures()).isEmpty();
        int each = THREADS / 2;
        assertThat(holder(a)).isEqualTo(100_000 - each * 70 + each * 30);
        assertThat(holder(b)).isEqualTo(100_000 + each * 70 - each * 30);
        assertThat(new InvariantChecker(db.jdbc()).check()).isEmpty();
    }

    @Test
    void randomTransfersAcrossHotAndColdAccountsKeepEveryInvariant() throws Exception {
        long seed = Long.getLong("settle.seed", System.nanoTime());
        System.out.println("OppositeDirectionConcurrencyTest seed=" + seed);
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            accounts.add(customer("C" + i, 50_000));
        }
        long totalBefore = accounts.stream().mapToLong(this::holder).sum();
        TransferService service = new LedgerTransferService(ledger, ZAR);

        var outcome = ConcurrentRunner.run(THREADS, i -> {
            Random random = new Random(seed + i);
            for (int n = 0; n < 10; n++) {
                // Skew towards the first two accounts so they are hot.
                Account from = accounts.get(random.nextInt(4) < 3 ? random.nextInt(2) : random.nextInt(accounts.size()));
                Account to = accounts.get(random.nextInt(accounts.size()));
                if (!from.equals(to)) {
                    try {
                        service.transfer(from.id(), to.id(), 1 + random.nextInt(500));
                    } catch (LedgerException e) {
                        // A drained hot account legitimately rejects; anything else fails the test.
                        if (e.reason() != LedgerException.Reason.INSUFFICIENT_FUNDS) {
                            throw e;
                        }
                    }
                }
            }
        });

        assertThat(outcome.failures()).as("seed %d", seed).isEmpty();
        assertThat(accounts.stream().mapToLong(this::holder).sum()).as("money conserved (seed %d)", seed).isEqualTo(totalBefore);
        assertThat(new InvariantChecker(db.jdbc()).check()).as("seed %d", seed).isEmpty();
    }

    private Account customer(String code, long openingBalance) {
        Account account = ledger.openAccount(code, code, AccountType.LIABILITY, ZAR, Money.of(0, ZAR));
        ledger.post(JournalEntryRequest.builder("DEPOSIT", ZAR)
                .debit(funding.id(), openingBalance)
                .credit(account.id(), openingBalance)
                .build());
        return account;
    }

    private long holder(Account account) {
        return ledger.balance(account.id()).holderAmount().minorUnits();
    }
}
