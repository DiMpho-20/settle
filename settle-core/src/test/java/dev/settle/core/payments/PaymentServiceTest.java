package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.Money;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@IntegrationTest
class PaymentServiceTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final Currency USD = Currency.getInstance("USD");

    @Autowired
    PaymentService payments;

    @Autowired
    LedgerFixtures fixtures;

    @Autowired
    Ledger ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    @Test
    void onUsTransferCompletesAndPostsOneBalancedEntry() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Account bob = fixtures.customer(ZAR, 0);

        Payment payment = payments.submitOnUs(new SubmitPayment(alice.id(), bob.id(), Money.of(2_500, ZAR), "rent"));

        assertThat(payment.state()).isEqualTo(PaymentState.COMPLETED);
        assertThat(payment.journalEntryId()).isNotNull();
        assertThat(fixtures.holderBalance(alice)).isEqualTo(7_500);
        assertThat(fixtures.holderBalance(bob)).isEqualTo(2_500);
        assertThat(entriesFor(payment.id())).isEqualTo(1);
        assertThat(transitions(payment.id())).containsExactly("RECEIVED", "COMPLETED");
    }

    @Test
    void insufficientFundsRejectsThePaymentWithNoLedgerEffect() {
        Account alice = fixtures.customer(ZAR, 1_000);
        Account bob = fixtures.customer(ZAR, 0);

        Payment payment = payments.submitOnUs(new SubmitPayment(alice.id(), bob.id(), Money.of(1_001, ZAR), null));

        assertThat(payment.state()).isEqualTo(PaymentState.REJECTED);
        assertThat(payment.rejectionReason()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(payment.journalEntryId()).isNull();
        assertThat(entriesFor(payment.id())).isZero();
        assertThat(fixtures.holderBalance(alice)).isEqualTo(1_000);
        assertThat(transitions(payment.id())).containsExactly("RECEIVED", "REJECTED");
    }

    @Test
    void unknownAccountIsAValidationErrorAndStoresNothing() {
        Account alice = fixtures.customer(ZAR, 1_000);
        long before = count();

        assertThatThrownBy(() -> payments.submitOnUs(
                        new SubmitPayment(alice.id(), new AccountId(Long.MAX_VALUE), Money.of(1, ZAR), null)))
                .isInstanceOf(PaymentValidationException.class)
                .hasMessageContaining("does not exist");
        assertThat(count()).isEqualTo(before);
    }

    @Test
    void currencyMismatchIsAValidationError() {
        Account alice = fixtures.customer(ZAR, 1_000);
        Account bob = fixtures.customer(USD, 0);

        assertThatThrownBy(() -> payments.submitOnUs(new SubmitPayment(alice.id(), bob.id(), Money.of(1, ZAR), null)))
                .isInstanceOf(PaymentValidationException.class);
    }

    @Test
    void internalAccountsCannotBeUsedAsPayers() {
        Account internal = ledger.openAccount("INT-" + UUID.randomUUID(), "internal", AccountType.ASSET, ZAR);
        Account bob = fixtures.customer(ZAR, 0);

        assertThatThrownBy(() -> payments.submitOnUs(new SubmitPayment(internal.id(), bob.id(), Money.of(1, ZAR), null)))
                .isInstanceOf(PaymentValidationException.class)
                .hasMessageContaining("not a customer account");
    }

    @Test
    void sameAccountOnBothSidesIsRejectedBeforeAnythingHappens() {
        Account alice = fixtures.customer(ZAR, 1_000);
        assertThatThrownBy(() -> new SubmitPayment(alice.id(), alice.id(), Money.of(1, ZAR), null))
                .isInstanceOf(PaymentValidationException.class);
    }

    @Test
    void databaseAllowsOnlyOneEntryOfEachTypePerPayment() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Account bob = fixtures.customer(ZAR, 0);
        Payment payment = payments.submitOnUs(new SubmitPayment(alice.id(), bob.id(), Money.of(100, ZAR), null));

        // A buggy retry posting the same payment's entry again must be stopped by the database (P1).
        assertThatThrownBy(() -> ledger.post(dev.settle.core.ledger.JournalEntryRequest
                        .builder(PaymentService.ON_US_ENTRY_TYPE, ZAR)
                        .reference("payment:" + payment.id())
                        .debit(alice.id(), 100)
                        .credit(bob.id(), 100)
                        .build()))
                .isInstanceOfSatisfying(LedgerException.class,
                        e -> assertThat(e.reason()).isEqualTo(LedgerException.Reason.DUPLICATE_ENTRY));
        assertThat(entriesFor(payment.id())).isEqualTo(1);
    }

    @Test
    void transitionsCannotBeRewritten() {
        Account alice = fixtures.customer(ZAR, 10_000);
        Account bob = fixtures.customer(ZAR, 0);
        Payment payment = payments.submitOnUs(new SubmitPayment(alice.id(), bob.id(), Money.of(100, ZAR), null));

        assertThatThrownBy(() -> jdbc.sql("UPDATE payment_transition SET to_state = 'REJECTED' WHERE payment_id = ?")
                        .param(payment.id()).update())
                .hasMessageContaining("permission denied");
    }

    private long entriesFor(UUID payment) {
        return jdbc.sql("SELECT count(*) FROM journal_entry WHERE reference = ?")
                .param("payment:" + payment).query(Long.class).single();
    }

    private List<String> transitions(UUID payment) {
        return jdbc.sql("SELECT to_state FROM payment_transition WHERE payment_id = ? ORDER BY id")
                .param(payment).query(String.class).list();
    }

    private long count() {
        return jdbc.sql("SELECT count(*) FROM payment").query(Long.class).single();
    }
}
