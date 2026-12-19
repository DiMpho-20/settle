package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.support.IntegrationTest;
import java.util.ArrayList;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.RepeatedTest;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Invariants L4 (cached balance equals the sum of postings) and L5 (balances sum to zero per
 * currency), checked after random sequences of balanced entries. Each run prints its seed; set
 * the system property {@code settle.seed} to replay a failure.
 */
@IntegrationTest
class CachedBalancePropertyTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final AccountType[] TYPES = AccountType.values();

    @Autowired
    Ledger ledger;

    @RepeatedTest(5)
    void randomBalancedEntriesKeepCachedBalancesProvable() {
        long seed = Long.getLong("settle.seed", System.nanoTime());
        System.out.println("CachedBalancePropertyTest seed=" + seed);
        Random random = new Random(seed);

        List<Account> accounts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            accounts.add(ledger.openAccount(
                    "P-" + UUID.randomUUID(), "property", TYPES[random.nextInt(TYPES.length)], ZAR));
        }
        Map<AccountId, Long> model = new HashMap<>();

        for (int i = 0; i < 100; i++) {
            JournalEntryRequest request = randomBalancedEntry(random, accounts);
            ledger.post(request);
            request.postings().forEach(p -> model.merge(p.accountId(), p.amount(), Long::sum));
        }

        long total = 0;
        for (Account account : accounts) {
            long cached = ledger.balance(account.id()).ledgerAmount().minorUnits();
            assertThat(cached).as("account %s (seed %d)", account.id(), seed)
                    .isEqualTo(model.getOrDefault(account.id(), 0L));
            total += cached;
        }
        assertThat(total).as("L5: balances of a closed set of accounts sum to zero (seed %d)", seed).isZero();
        assertThat(ledger.verifyBalances()).as("L4 (seed %d)", seed).isEmpty();
    }

    private static JournalEntryRequest randomBalancedEntry(Random random, List<Account> accounts) {
        var builder = JournalEntryRequest.builder("RANDOM", ZAR);
        int debits = 1 + random.nextInt(2);
        long total = 0;
        for (int d = 0; d < debits; d++) {
            long amount = 1 + random.nextInt(100_000);
            builder.debit(pick(random, accounts), amount);
            total += amount;
        }
        // Split the total across one to three credits.
        int credits = 1 + random.nextInt(3);
        long remaining = total;
        for (int c = 0; c < credits - 1 && remaining > 1; c++) {
            long part = random.nextLong(1, remaining);
            builder.credit(pick(random, accounts), part);
            remaining -= part;
        }
        builder.credit(pick(random, accounts), remaining);
        return builder.build();
    }

    private static AccountId pick(Random random, List<Account> accounts) {
        return accounts.get(random.nextInt(accounts.size())).id();
    }
}
