package dev.settle.core.support;

import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.StatusReportHandler;
import dev.settle.core.payments.SubmitPayment;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Instant;
import java.util.Comparator;
import java.util.Currency;
import java.util.UUID;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Takes off-us payments through clearing, each test in a currency of its own. */
@TestComponent
public class ClearedPayments {

    private final PaymentService payments;
    private final StatusReportHandler reports;
    private final InstructionLog instructions;
    private final LedgerFixtures fixtures;
    private final JdbcClient jdbc;

    ClearedPayments(PaymentService payments, StatusReportHandler reports, InstructionLog instructions,
                    LedgerFixtures fixtures, JdbcClient jdbc) {
        this.payments = payments;
        this.reports = reports;
        this.instructions = instructions;
        this.fixtures = fixtures;
        this.jdbc = jdbc;
    }

    /**
     * A currency no cycle exists for. Cycles are kept per currency, so a test that moves the clock
     * and settles does not disturb the ones that share its database.
     */
    public Currency unusedCurrency() {
        var used = jdbc.sql("SELECT currency FROM account UNION SELECT currency FROM settlement_cycle").query(String.class).list();
        return Currency.getAvailableCurrencies().stream()
                .filter(c -> c.getDefaultFractionDigits() == 2 && !c.getCurrencyCode().equals("ZAR"))
                .filter(c -> !used.contains(c.getCurrencyCode()))
                .min(Comparator.comparing(Currency::getCurrencyCode)).orElseThrow();
    }

    /** A payment of {@code minorUnits} to B-1 at the bank, acknowledged and waiting for its report. */
    public Payment routed(Currency currency, StubParticipant bank, long minorUnits) {
        Account payer = fixtures.customer(currency, minorUnits);
        Payment payment = payments.submit(SubmitPayment.offUs(payer.id(), new Beneficiary(bank.code(), "B-1", null),
                Money.of(minorUnits, currency), null));
        Await.until(() -> state(payment.id()) == PaymentState.ROUTED);
        return payment;
    }

    public Payment cleared(Currency currency, StubParticipant bank, long minorUnits) {
        Payment payment = routed(currency, bank, minorUnits);
        report(payment, bank, TransactionStatus.ACSC);
        return payment;
    }

    public StatusReportHandler.Handled report(Payment payment, StubParticipant bank, TransactionStatus status) {
        return reports.handle(bank.code(), new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), messageId(payment),
                payment.id().toString(), status, status == TransactionStatus.RJCT ? "NARR" : null, null), "{}");
    }

    public String messageId(Payment payment) {
        return instructions.forPayment(payment.id()).orElseThrow().messageId().toString();
    }

    public PaymentState state(UUID payment) {
        return payments.find(payment).orElseThrow().state();
    }

    /** The settlement cycle a cleared payment is in. */
    public long cycleOf(Payment payment) {
        return jdbc.sql("SELECT settlement_cycle_id FROM payment WHERE id = ?").param(payment.id()).query(Long.class).single();
    }
}
