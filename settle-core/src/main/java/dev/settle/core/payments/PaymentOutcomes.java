package dev.settle.core.payments;

import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import org.springframework.stereotype.Component;

/**
 * The two ways an off-us payment ends, each posting its ledger entry and moving the state in the
 * caller's transaction. Callers hold the payment's row lock and have the evidence.
 */
@Component
class PaymentOutcomes {

    static final String CLEARED_ENTRY_TYPE = "PAYMENT_CLEARED";
    static final String REVERSED_ENTRY_TYPE = "PAYMENT_REVERSED";

    private final PaymentRepository payments;
    private final InternalAccounts internalAccounts;
    private final Ledger ledger;
    private final ClearingCycles cycles;
    private final PaymentMetrics metrics;

    PaymentOutcomes(PaymentRepository payments, InternalAccounts internalAccounts, Ledger ledger, ClearingCycles cycles,
                    PaymentMetrics metrics) {
        this.payments = payments;
        this.internalAccounts = internalAccounts;
        this.ledger = ledger;
        this.cycles = cycles;
        this.metrics = metrics;
    }

    /** The beneficiary was credited: what was in transit is now owed to their bank, until settlement. */
    PaymentState clear(Payment payment, String cause) {
        var currency = payment.amount().currency();
        String participantCode = payment.beneficiary().bankCode();
        // Before the ledger locks its accounts: settlement takes the cycle and then the accounts too.
        ClearingCycles.Clearing clearing = cycles.clearNow(currency);
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(CLEARED_ENTRY_TYPE, currency)
                .reference(PaymentRepository.reference(payment.id()))
                .description("cleared by " + participantCode)
                .debit(internalAccounts.inTransit(currency), payment.amount().minorUnits())
                .credit(internalAccounts.dueTo(participantCode, currency), payment.amount().minorUnits())
                .build());
        movedOrFail(payment, payments.clear(payment.id(), payment.state(), cause, entry, clearing));
        metrics.decided(payment, PaymentState.CLEARED);
        return PaymentState.CLEARED;
    }

    /** The beneficiary was not and will not be credited: the payer gets the money back. */
    PaymentState reverse(Payment payment, String reasonCode, String explanation, String cause) {
        var currency = payment.amount().currency();
        String reason = explanation == null ? reasonCode : reasonCode + ": " + explanation;
        ledger.awaitUnlocked(payment.payer());
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(REVERSED_ENTRY_TYPE, currency)
                .reference(PaymentRepository.reference(payment.id()))
                .description("not paid by beneficiary bank: " + reason)
                .debit(internalAccounts.inTransit(currency), payment.amount().minorUnits())
                .credit(payment.payer(), payment.amount().minorUnits())
                .build());
        // While ROUTED or UNKNOWN the payment's entry is still the acceptance entry.
        payments.insertReversal(payment.id(), payment.journalEntryId(), entry, reason);
        movedOrFail(payment, payments.transition(payment.id(), payment.state(), PaymentState.REVERSED, cause, entry,
                reasonCode));
        metrics.decided(payment, PaymentState.REVERSED);
        return PaymentState.REVERSED;
    }

    private static void movedOrFail(Payment payment, boolean moved) {
        // The row is locked, so this cannot lose a race; failing loudly rolls back the posting.
        if (!moved) {
            throw new IllegalStateException("Payment " + payment.id() + " left " + payment.state() + " under lock");
        }
    }
}
