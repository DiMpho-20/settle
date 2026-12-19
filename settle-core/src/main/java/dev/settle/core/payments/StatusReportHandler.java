package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.paymentswitch.InboundMessageLog;
import dev.settle.core.paymentswitch.InboundMessageLog.Outcome;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.StoredInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

/**
 * Applies a participant's status report to the payment it answers, at most once.
 *
 * <ul>
 *   <li>ACSC: {@code ROUTED -> CLEARED}, posting PAYMENT_CLEARED (in-transit to due-to-participant).
 *   <li>RJCT: {@code ROUTED -> REVERSED}, posting PAYMENT_REVERSED (in-transit back to the payer)
 *       and a reversal row linking the original and reversing entries.
 * </ul>
 *
 * A report for an ACCEPTED payment proves the instruction arrived, so the payment is first moved
 * to ROUTED in the same transaction. The report, the postings and the transitions commit
 * together, and the report's message id is recorded in that transaction: a redelivered report
 * finds its id already there and changes nothing.
 */
@Component
public class StatusReportHandler {

    private static final Logger log = LoggerFactory.getLogger(StatusReportHandler.class);
    static final String MESSAGE_TYPE = "PaymentStatusReport";
    static final String CLEARED_ENTRY_TYPE = "PAYMENT_CLEARED";
    static final String REVERSED_ENTRY_TYPE = "PAYMENT_REVERSED";

    public enum Result { APPLIED, IGNORED, UNMATCHED, DUPLICATE }

    public record Handled(Result result, UUID paymentId, PaymentState paymentState, String detail) {}

    private final PaymentRepository payments;
    private final InstructionLog instructions;
    private final InboundMessageLog inbound;
    private final InternalAccounts internalAccounts;
    private final Ledger ledger;
    private final TransactionRunner tx;

    StatusReportHandler(PaymentRepository payments, InstructionLog instructions, InboundMessageLog inbound,
                        InternalAccounts internalAccounts, Ledger ledger, TransactionRunner tx) {
        this.payments = payments;
        this.instructions = instructions;
        this.inbound = inbound;
        this.internalAccounts = internalAccounts;
        this.ledger = ledger;
        this.tx = tx;
    }

    /** Handles a report from {@code participantCode}; {@code payload} is the raw body, kept for audit. */
    public Handled handle(String participantCode, PaymentStatusReport report, String payload) {
        Optional<InboundMessageLog.Entry> seen = inbound.find(report.messageId());
        if (seen.isPresent()) {
            return duplicate(seen.get());
        }
        try {
            return tx.run(status -> apply(participantCode, report, payload));
        } catch (DuplicateKeyException e) {
            // A concurrent delivery of the same report committed first; this one rolled back whole.
            return duplicate(inbound.find(report.messageId()).orElseThrow(() -> e));
        }
    }

    private Handled apply(String participantCode, PaymentStatusReport report, String payload) {
        Optional<StoredInstruction> instruction = parseUuid(report.originalMessageId()).flatMap(instructions::byMessageId)
                .filter(i -> i.participantCode().equals(participantCode));
        if (instruction.isEmpty()) {
            String detail = "no instruction " + report.originalMessageId() + " sent to " + participantCode;
            inbound.record(report.messageId(), participantCode, MESSAGE_TYPE, payload, null, Outcome.UNMATCHED, detail);
            log.warn("Unmatched status report {}: {}", report.messageId(), detail);
            return new Handled(Result.UNMATCHED, null, null, detail);
        }

        UUID paymentId = instruction.get().paymentId();
        Payment payment = payments.lock(paymentId).orElseThrow();
        String cause = report.transactionStatus() + " from " + participantCode + " (" + report.messageId() + ")";

        if (payment.state() == PaymentState.ACCEPTED) {
            payments.transition(paymentId, PaymentState.ACCEPTED, PaymentState.ROUTED,
                    "status report proves delivery: " + cause, null, null);
            payment = payments.find(paymentId).orElseThrow();
        }
        if (payment.state() != PaymentState.ROUTED && payment.state() != PaymentState.UNKNOWN) {
            String detail = "payment already " + payment.state();
            inbound.record(report.messageId(), participantCode, MESSAGE_TYPE, payload, paymentId, Outcome.IGNORED, detail);
            log.info("Ignored status report {} for payment {}: {}", report.messageId(), paymentId, detail);
            return new Handled(Result.IGNORED, paymentId, payment.state(), detail);
        }

        PaymentState next = report.transactionStatus() == TransactionStatus.ACSC
                ? clear(payment, participantCode, cause)
                : reverse(payment, report, cause);
        inbound.record(report.messageId(), participantCode, MESSAGE_TYPE, payload, paymentId, Outcome.APPLIED, null);
        log.info("Payment {} {} by {}", paymentId, next, report.messageId());
        return new Handled(Result.APPLIED, paymentId, next, null);
    }

    private PaymentState clear(Payment payment, String participantCode, String cause) {
        var currency = payment.amount().currency();
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(CLEARED_ENTRY_TYPE, currency)
                .reference(PaymentRepository.reference(payment.id()))
                .description("cleared by " + participantCode)
                .debit(internalAccounts.inTransit(currency), payment.amount().minorUnits())
                .credit(internalAccounts.dueTo(participantCode, currency), payment.amount().minorUnits())
                .build());
        transitionOrFail(payment, PaymentState.CLEARED, cause, entry, null);
        return PaymentState.CLEARED;
    }

    private PaymentState reverse(Payment payment, PaymentStatusReport report, String cause) {
        var currency = payment.amount().currency();
        String reason = report.statusReason()
                + (report.additionalInformation() == null ? "" : ": " + report.additionalInformation());
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(REVERSED_ENTRY_TYPE, currency)
                .reference(PaymentRepository.reference(payment.id()))
                .description("rejected by beneficiary bank: " + reason)
                .debit(internalAccounts.inTransit(currency), payment.amount().minorUnits())
                .credit(payment.payer(), payment.amount().minorUnits())
                .build());
        // While ROUTED or UNKNOWN the payment's entry is still the acceptance entry.
        payments.insertReversal(payment.id(), payment.journalEntryId(), entry, reason);
        transitionOrFail(payment, PaymentState.REVERSED, cause, entry, report.statusReason());
        return PaymentState.REVERSED;
    }

    private void transitionOrFail(Payment payment, PaymentState to, String cause, JournalEntryId entry, String reason) {
        // The row is locked, so this cannot lose a race; failing loudly rolls back the posting.
        if (!payments.transition(payment.id(), payment.state(), to, cause, entry, reason)) {
            throw new IllegalStateException("Payment " + payment.id() + " left " + payment.state() + " under lock");
        }
    }

    private Handled duplicate(InboundMessageLog.Entry entry) {
        PaymentState state = entry.paymentId() == null ? null
                : payments.find(entry.paymentId()).map(Payment::state).orElse(null);
        return new Handled(Result.DUPLICATE, entry.paymentId(), state, "already received: " + entry.outcome());
    }

    private static Optional<UUID> parseUuid(String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
