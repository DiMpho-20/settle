package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.support.IntegrationTest;
import dev.settle.core.support.LedgerFixtures;
import java.util.Currency;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

@IntegrationTest
class OffUsAcceptanceTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Autowired
    PaymentService payments;

    @Autowired
    LedgerFixtures fixtures;

    @Autowired
    InternalAccounts internalAccounts;

    @Autowired
    Ledger ledger;

    @Autowired
    JdbcClient jdbc;

    @Test
    void acceptanceMovesFundsFromPayerToInTransit() {
        Account alice = fixtures.customer(ZAR, 10_000);
        long inTransitBefore = inTransit();

        Payment payment = payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary("SIMA", "B-100", "Bob"),
                Money.of(2_500, ZAR), "invoice 7"));

        assertThat(payment.state()).isEqualTo(PaymentState.ACCEPTED);
        assertThat(payment.isOffUs()).isTrue();
        assertThat(payment.beneficiary()).isEqualTo(new Beneficiary("SIMA", "B-100", "Bob"));
        assertThat(fixtures.holderBalance(alice)).isEqualTo(7_500);
        assertThat(inTransit() - inTransitBefore).isEqualTo(2_500);
        assertThat(jdbc.sql("SELECT entry_type FROM journal_entry WHERE reference = ?")
                .param("payment:" + payment.id()).query(String.class).list()).containsExactly("PAYMENT_ACCEPTED");
    }

    @Test
    void insufficientFundsIsRejectedWithNothingInTransit() {
        Account alice = fixtures.customer(ZAR, 100);
        long inTransitBefore = inTransit();

        Payment payment = payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary("SIMA", "B-100", null),
                Money.of(101, ZAR), null));

        assertThat(payment.state()).isEqualTo(PaymentState.REJECTED);
        assertThat(inTransit()).isEqualTo(inTransitBefore);
    }

    @Test
    void unknownBankIsAValidationError() {
        Account alice = fixtures.customer(ZAR, 100);
        assertThatThrownBy(() -> payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary("NOBANK", "B-1", null),
                        Money.of(1, ZAR), null)))
                .isInstanceOf(PaymentValidationException.class)
                .hasMessageContaining("unknown bank code");
    }

    @Test
    void ownBankCodeMustUseALocalPayee() {
        Account alice = fixtures.customer(ZAR, 100);
        assertThatThrownBy(() -> payments.submit(SubmitPayment.offUs(alice.id(), new Beneficiary("SETTLE", "B-1", null),
                        Money.of(1, ZAR), null)))
                .isInstanceOf(PaymentValidationException.class);
    }

    @Test
    void internalAccountsCannotPay() {
        Account bob = fixtures.customer(ZAR, 0);
        assertThatThrownBy(() -> payments.submit(new SubmitPayment(internalAccounts.inTransit(ZAR), bob.id(),
                        Money.of(1, ZAR), null)))
                .isInstanceOf(PaymentValidationException.class)
                .hasMessageContaining("not a customer account");
    }

    @Test
    void fingerprintDistinguishesBeneficiaries() {
        Account alice = fixtures.customer(ZAR, 0);
        var a = SubmitPayment.offUs(alice.id(), new Beneficiary("SIMA", "B-1", null), Money.of(1, ZAR), null);
        var b = SubmitPayment.offUs(alice.id(), new Beneficiary("SIMA", "B-2", null), Money.of(1, ZAR), null);
        assertThat(a.fingerprint()).isNotEqualTo(b.fingerprint());
    }

    private long inTransit() {
        return ledger.balance(internalAccounts.inTransit(ZAR)).holderAmount().minorUnits();
    }
}
