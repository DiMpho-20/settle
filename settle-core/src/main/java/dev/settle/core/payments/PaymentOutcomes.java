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

    PaymentOutcomes(PaymentRepository payments, InternalAccounts internalAccounts, Ledger ledger) {
        this.payments = payments;
        this.internalAccounts = internalAccounts;
        this.ledger = ledger;
    }

    /** The beneficiary was credited: what was in transit is now owed to their bank. */
    PaymentState clear(Payment payment, String cause) {
        var currency = payment.amount().currency();
        String participantCode = payment.beneficiary().bankCode();
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(CLEARED_ENTRY_TYPE, currency)
                .reference(PaymentRepository.reference(payment.id()))
                .description("cleared by " + participantCode)
                .debit(internalAccounts.inTransit(currency), payment.amount().minorUnits())
                .credit(internalAccounts.dueTo(participantCode, currency), payment.amount().minorUnits())
                .build());
        transitionOrFail(payment, PaymentState.CLEARED, cause, entry, null);
        return PaymentState.CLEARED;
    }

    /** The beneficiary was not and will not be credited: the payer gets the money back. */
    PaymentState reverse(Payment payment, String reasonCode, String explanation, String cause) {
        var currency = payment.amount().currency();
        String reason = explanation == null ? reasonCode : reasonCode + ": " + explanation;
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(REVERSED_ENTRY_TYPE, currency)
                .reference(PaymentRepository.reference(payment.id()))
                .description("not paid by beneficiary bank: " + reason)
                .debit(internalAccounts.inTransit(currency), payment.amount().minorUnits())
                .credit(payment.payer(), payment.amount().minorUnits())
                .build());
        // While ROUTED or UNKNOWN the payment's entry is still the acceptance entry.
        payments.insertReversal(payment.id(), payment.journalEntryId(), entry, reason);
        transitionOrFail(payment, PaymentState.REVERSED, cause, entry, reasonCode);
        return PaymentState.REVERSED;
    }

    private void transitionOrFail(Payment payment, PaymentState to, String cause, JournalEntryId entry, String reason) {
        // The row is locked, so this cannot lose a race; failing loudly rolls back the posting.
        if (!payments.transition(payment.id(), payment.state(), to, cause, entry, reason)) {
            throw new IllegalStateException("Payment " + payment.id() + " left " + payment.state() + " under lock");
        }
    }
}
