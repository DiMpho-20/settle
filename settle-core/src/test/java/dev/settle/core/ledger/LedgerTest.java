package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.LedgerException.Reason;
import dev.settle.core.support.IntegrationTest;
import java.util.Currency;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class LedgerTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final Currency USD = Currency.getInstance("USD");

    @Autowired
    Ledger ledger;

    @Autowired
    JdbcClient jdbc;

    @Test
    void transferMovesMoneyAndKeepsTheEntryBalanced() {
        Account settlement = open(AccountType.ASSET, ZAR);
        Account funding = open(AccountType.EQUITY, ZAR);
        Account alice = open(AccountType.LIABILITY, ZAR);
        Account bob = open(AccountType.LIABILITY, ZAR);

        ledger.post(JournalEntryRequest.builder("OPENING_BALANCE", ZAR)
                .debit(settlement.id(), 10_000)
                .credit(funding.id(), 10_000)
                .build());
        ledger.post(JournalEntryRequest.builder("DEPOSIT", ZAR)
                .debit(funding.id(), 5_000)
                .credit(alice.id(), 5_000)
                .build());
        JournalEntryId transfer = ledger.post(JournalEntryRequest.builder("TRANSFER", ZAR)
                .reference("test-transfer")
                .debit(alice.id(), 1_250)
                .credit(bob.id(), 1_250)
                .build());

        assertThat(ledger.balance(alice.id()).holderAmount()).isEqualTo(Money.of(3_750, ZAR));
        assertThat(ledger.balance(bob.id()).holderAmount()).isEqualTo(Money.of(1_250, ZAR));
        assertThat(ledger.balance(settlement.id()).holderAmount()).isEqualTo(Money.of(10_000, ZAR));
        assertThat(ledger.balance(alice.id()).ledgerAmount()).isEqualTo(Money.of(-3_750, ZAR));

        Long sum = jdbc.sql("SELECT sum(amount) FROM posting WHERE journal_entry_id = ?")
                .param(transfer.value()).query(Long.class).single();
        assertThat(sum).isZero();
        assertThat(ledger.verifyBalances()).isEmpty();
    }

    @Test
    void balanceVersionIncrementsOnEachChange() {
        Account a = open(AccountType.ASSET, ZAR);
        Account b = open(AccountType.LIABILITY, ZAR);
        ledger.post(JournalEntryRequest.builder("TEST", ZAR).debit(a.id(), 1).credit(b.id(), 1).build());
        ledger.post(JournalEntryRequest.builder("TEST", ZAR).debit(a.id(), 1).credit(b.id(), 1).build());
        assertThat(ledger.balance(a.id()).version()).isEqualTo(2);
    }

    @Test
    void postingToAnUnknownAccountFailsAndWritesNothing() {
        Account a = open(AccountType.ASSET, ZAR);
        long entriesBefore = count("journal_entry");

        assertThatThrownBy(() -> ledger.post(JournalEntryRequest.builder("TEST", ZAR)
                        .debit(a.id(), 100)
                        .credit(new AccountId(Long.MAX_VALUE), 100)
                        .build()))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason()).isEqualTo(Reason.ACCOUNT_NOT_FOUND));

        assertThat(count("journal_entry")).isEqualTo(entriesBefore);
        assertThat(ledger.balance(a.id()).ledgerAmount().isZero()).isTrue();
    }

    @Test
    void crossCurrencyEntryIsRejected() {
        Account zar = open(AccountType.ASSET, ZAR);
        Account usd = open(AccountType.LIABILITY, USD);

        assertThatThrownBy(() -> ledger.post(JournalEntryRequest.builder("TEST", ZAR)
                        .debit(zar.id(), 100)
                        .credit(usd.id(), 100)
                        .build()))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason()).isEqualTo(Reason.CURRENCY_MISMATCH));
    }

    @Test
    void duplicateAccountCodeIsRejected() {
        String code = "DUP-" + UUID.randomUUID();
        ledger.openAccount(code, "first", AccountType.ASSET, ZAR);
        assertThatThrownBy(() -> ledger.openAccount(code, "second", AccountType.ASSET, ZAR))
                .isInstanceOfSatisfying(LedgerException.class, e -> assertThat(e.reason()).isEqualTo(Reason.DUPLICATE_ACCOUNT_CODE));
    }

    @Test
    void sameAccountMayAppearOnBothSidesOfAnEntry() {
        Account a = open(AccountType.ASSET, ZAR);
        Account b = open(AccountType.LIABILITY, ZAR);
        ledger.post(JournalEntryRequest.builder("TEST", ZAR)
                .debit(a.id(), 300)
                .credit(a.id(), 100)
                .credit(b.id(), 200)
                .build());
        assertThat(ledger.balance(a.id()).ledgerAmount()).isEqualTo(Money.of(200, ZAR));
        assertThat(ledger.verifyBalances()).isEmpty();
    }

    @Test
    void postingBeyondTheFloorIsRejectedWithoutWritingAnything() {
        Account funding = open(AccountType.EQUITY, ZAR);
        Account customer = ledger.openAccount("C-" + UUID.randomUUID(), "c", AccountType.LIABILITY, ZAR, Money.of(-500, ZAR));
        Account other = open(AccountType.LIABILITY, ZAR);
        ledger.post(JournalEntryRequest.builder("DEPOSIT", ZAR).debit(funding.id(), 1_000).credit(customer.id(), 1_000).build());
        long entriesBefore = count("journal_entry");

        // 1_000 balance with a 500 overdraft limit: 1_500 is allowed, 1_501 is not.
        PostingResult rejected = ledger.tryPost(JournalEntryRequest.builder("TRANSFER", ZAR)
                .debit(customer.id(), 1_501).credit(other.id(), 1_501).build());
        assertThat(rejected).isInstanceOfSatisfying(PostingResult.Rejected.class,
                r -> assertThat(r.reason()).isEqualTo(Reason.INSUFFICIENT_FUNDS));
        assertThat(count("journal_entry")).isEqualTo(entriesBefore);

        ledger.post(JournalEntryRequest.builder("TRANSFER", ZAR).debit(customer.id(), 1_500).credit(other.id(), 1_500).build());
        assertThat(ledger.balance(customer.id()).holderAmount()).isEqualTo(Money.of(-500, ZAR));
        assertThat(ledger.balance(customer.id()).holderFloor()).isEqualTo(Money.of(-500, ZAR));
    }

    @Test
    void databaseRejectsABalanceBelowTheFloorEvenIfTheApplicationIsBypassed() {
        Account customer = ledger.openAccount("C-" + UUID.randomUUID(), "c", AccountType.LIABILITY, ZAR, Money.of(0, ZAR));
        assertThatThrownBy(() -> jdbc.sql("""
                        WITH e AS (INSERT INTO journal_entry (entry_type, currency) VALUES ('TEST', 'ZAR') RETURNING id)
                        INSERT INTO posting (journal_entry_id, account_id, amount) SELECT id, ?, 1 FROM e
                        """).param(customer.id().value()).update())
                .hasMessageContaining("account_balance_within_floor");
    }

    private Account open(AccountType type, Currency currency) {
        return ledger.openAccount("ACC-" + UUID.randomUUID(), "test", type, currency);
    }

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }
}
