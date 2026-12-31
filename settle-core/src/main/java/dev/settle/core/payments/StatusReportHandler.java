package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.paymentswitch.InboundMessageLog;
import dev.settle.core.paymentswitch.InboundMessageLog.ConflictKind;
import dev.settle.core.paymentswitch.InboundMessageLog.Outcome;
import dev.settle.core.paymentswitch.InstructionLog;
import dev.settle.core.paymentswitch.StoredInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Applies a participant's status report to the payment it answers, at most once. It does not
 * matter whether the bank sent the report by itself or in answer to an enquiry: a bank uses the
 * same report, with the same message id, for both.
 *
 * <ul>
 *   <li>ACSC: {@code ROUTED} or {@code UNKNOWN -> CLEARED}, posting PAYMENT_CLEARED (in-transit to due-to-participant).
 *   <li>RJCT: {@code ROUTED} or {@code UNKNOWN -> REVERSED}, posting PAYMENT_REVERSED (in-transit back to the payer)
 *       and a reversal row linking the original and reversing entries.
 *   <li>PDNG: {@code UNKNOWN -> ROUTED}, posting nothing. The bank has it but has not decided.
 * </ul>
 *
 * A report for an ACCEPTED payment proves the instruction arrived, so the payment is first moved
 * to ROUTED in the same transaction. The report, the postings and the transitions commit
 * together, and the report's message id is recorded in that transaction: a redelivered report
 * finds its id already there and changes nothing.
 *
 * <p>A report that cannot be right as it is changes nothing either and is kept as a conflict for a
 * person: one that contradicts a final outcome, one whose id the bank used before for something
 * else, and one whose two references name different payments.
 */
@Component
public class StatusReportHandler {

    private static final Logger log = LoggerFactory.getLogger(StatusReportHandler.class);
    static final String MESSAGE_TYPE = "PaymentStatusReport";

    public enum Result { APPLIED, IGNORED, CONFLICT, UNMATCHED, DUPLICATE }

    public record Handled(Result result, UUID paymentId, PaymentState paymentState, String detail) {}

    private final PaymentRepository payments;
    private final InstructionLog instructions;
    private final InboundMessageLog inbound;
    private final PaymentOutcomes outcomes;
    private final TransactionRunner tx;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final ResolutionProperties resolution;
    private final FaultPoints faults;
    private final PaymentContext context;
    private final PaymentMetrics metrics;
    private final Clock clock;
    private final JsonMapper json;

    StatusReportHandler(PaymentRepository payments, InstructionLog instructions, InboundMessageLog inbound,
                        PaymentOutcomes outcomes, TransactionRunner tx, AccountGate accounts, InTransitGate gate,
                        ResolutionProperties resolution, FaultPoints faults, PaymentContext context, PaymentMetrics metrics, Clock clock,
                        JsonMapper json) {
        this.payments = payments;
        this.instructions = instructions;
        this.inbound = inbound;
        this.outcomes = outcomes;
        this.tx = tx;
        this.accounts = accounts;
        this.gate = gate;
        this.resolution = resolution;
        this.faults = faults;
        this.context = context;
        this.metrics = metrics;
        this.clock = clock;
        this.json = json;
    }

    /** Handles a report from {@code participantCode}; {@code payload} is the raw body, kept for audit. */
    public Handled handle(String participantCode, PaymentStatusReport report, String payload) {
        Handled handled = applyOnce(participantCode, report, payload);
        metrics.reported(handled.result());
        return handled;
    }

    private Handled applyOnce(String participantCode, PaymentStatusReport report, String payload) {
        Optional<InboundMessageLog.Entry> seen = inbound.find(participantCode, report.messageId());
        if (seen.isPresent()) {
            return idSeenBefore(seen.get(), participantCode, report, payload);
        }
        try {
            Supplier<Handled> work = () -> gate.enter(() -> tx.run(status -> apply(participantCode, report, payload)));
            // Only a rejection needs the payer's account, to give the money back.
            Optional<AccountId> refunded = report.transactionStatus() == TransactionStatus.RJCT
                    ? instructionOf(participantCode, report).flatMap(i -> payments.find(i.paymentId())).map(Payment::payer)
                    : Optional.empty();
            return refunded.isEmpty() ? work.get() : accounts.enterRefund(refunded.get(), work);
        } catch (DuplicateKeyException e) {
            // A concurrent report with the same id committed first; this one rolled back whole.
            return idSeenBefore(inbound.find(participantCode, report.messageId()).orElseThrow(() -> e), participantCode, report, payload);
        }
    }

    private Optional<StoredInstruction> instructionOf(String participantCode, PaymentStatusReport report) {
        return parseUuid(report.originalMessageId()).flatMap(instructions::byMessageId)
                .filter(i -> i.participantCode().equals(participantCode));
    }

    private Handled apply(String participantCode, PaymentStatusReport report, String payload) {
        Optional<StoredInstruction> instruction = instructionOf(participantCode, report);
        if (instruction.isEmpty()) {
            String detail = "no instruction " + report.originalMessageId() + " sent to " + participantCode;
            record(report, participantCode, payload, null, Outcome.UNMATCHED, null, detail);
            log.warn("Unmatched status report {}: {}", report.messageId(), detail);
            return new Handled(Result.UNMATCHED, null, null, detail);
        }

        // The bank may have lost the correlation id in a crash; the payment has it.
        UUID paymentId = instruction.get().paymentId();
        try (var ignored = context.about(paymentId)) {
            return apply(participantCode, report, payload, paymentId);
        }
    }

    private Handled apply(String participantCode, PaymentStatusReport report, String payload, UUID paymentId) {
        Payment payment = payments.lock(paymentId).orElseThrow();
        String cause = report.transactionStatus() + " from " + participantCode + " (" + report.messageId() + ")";

        if (!report.originalEndToEndId().equals(paymentId.toString())) {
            String detail = "it answers the instruction for this payment, but names payment " + report.originalEndToEndId();
            record(report, participantCode, payload, paymentId, Outcome.CONFLICT, ConflictKind.TWO_PAYMENTS, detail);
            log.warn("Status report {} not applied to payment {}: {}", report.messageId(), paymentId, detail);
            return new Handled(Result.CONFLICT, paymentId, payment.state(), detail);
        }
        if (payment.state() == PaymentState.ACCEPTED) {
            payments.transition(paymentId, PaymentState.ACCEPTED, PaymentState.ROUTED,
                    "status report proves delivery: " + cause, null, null, nextDeadline());
            payment = payments.find(paymentId).orElseThrow();
        }
        if (payment.state() != PaymentState.ROUTED && payment.state() != PaymentState.UNKNOWN) {
            boolean conflict = contradicts(report.transactionStatus(), payment.state());
            String detail = "payment already " + payment.state()
                    + (conflict ? ", but " + participantCode + " reports " + report.transactionStatus() : "");
            record(report, participantCode, payload, paymentId, conflict ? Outcome.CONFLICT : Outcome.IGNORED,
                    conflict ? ConflictKind.OUTCOME : null, detail);
            if (conflict) {
                log.warn("Status report {} contradicts payment {}: {}", report.messageId(), paymentId, detail);
            } else {
                log.info("Ignored status report {} for payment {}: {}", report.messageId(), paymentId, detail);
            }
            return new Handled(conflict ? Result.CONFLICT : Result.IGNORED, paymentId, payment.state(), detail);
        }

        PaymentState next = switch (report.transactionStatus()) {
            case ACSC -> outcomes.clear(payment, cause);
            case RJCT -> outcomes.reverse(payment, report.statusReason(), report.additionalInformation(), cause);
            case PDNG -> stillProcessing(payment, cause);
        };
        record(report, participantCode, payload, paymentId, Outcome.APPLIED, null, null);
        faults.reach(FaultPoints.Point.BEFORE_REPORT_COMMIT);
        log.info("Payment {} {} by {}", paymentId, next, report.messageId());
        return new Handled(Result.APPLIED, paymentId, next, null);
    }

    /** The bank has the instruction but no decision: wait for its report again before asking. */
    private PaymentState stillProcessing(Payment payment, String cause) {
        if (payment.state() == PaymentState.UNKNOWN) {
            payments.transition(payment.id(), PaymentState.UNKNOWN, PaymentState.ROUTED, cause, null, null, nextDeadline());
        }
        return PaymentState.ROUTED;
    }

    private Instant nextDeadline() {
        return clock.instant().plus(resolution.reportDeadline());
    }

    private void record(PaymentStatusReport report, String participantCode, String payload, UUID paymentId,
                        Outcome outcome, ConflictKind conflict, String detail) {
        inbound.record(report.messageId(), participantCode, MESSAGE_TYPE, payload, paymentId,
                report.transactionStatus(), outcome, conflict, detail);
    }

    /** Whether a final report says the opposite of the outcome the payment already has. */
    private static boolean contradicts(TransactionStatus reported, PaymentState state) {
        return switch (reported) {
            case ACSC -> state == PaymentState.REVERSED;
            case RJCT -> state == PaymentState.CLEARED || state == PaymentState.SETTLED;
            case PDNG -> false;
        };
    }

    private Handled idSeenBefore(InboundMessageLog.Entry earlier, String participantCode, PaymentStatusReport report, String payload) {
        if (saysTheSame(earlier, report, payload)) {
            return duplicate(earlier);
        }
        UUID paymentId = instructionOf(participantCode, report).map(StoredInstruction::paymentId).orElse(null);
        String detail = "it has the id of an earlier report with other content: "
                + (earlier.reportedStatus() == null ? "a report" : earlier.reportedStatus())
                + (earlier.paymentId() == null ? " for no known payment" : " for payment " + earlier.paymentId());
        Outcome outcome = paymentId == null ? Outcome.UNMATCHED : Outcome.CONFLICT;
        try {
            tx.run(status -> {
                record(report, participantCode, payload, paymentId, outcome, ConflictKind.REUSED_ID, detail);
                return null;
            });
        } catch (DuplicateKeyException e) {
            return new Handled(Result.DUPLICATE, paymentId, stateOf(paymentId), "already received: " + outcome);
        }
        log.warn("Status report {} from {} not applied: {}", report.messageId(), participantCode, detail);
        return new Handled(paymentId == null ? Result.UNMATCHED : Result.CONFLICT, paymentId, stateOf(paymentId), detail);
    }

    /**
     * Whether the two reports say the same about the same payment. The time a bank wrote a report and
     * its additional text may differ when it writes the report again.
     */
    private boolean saysTheSame(InboundMessageLog.Entry earlier, PaymentStatusReport report, String payload) {
        if (earlier.payload().equals(payload)) {
            return true;
        }
        try {
            PaymentStatusReport before = json.readValue(earlier.payload(), PaymentStatusReport.class);
            return before != null && before.originalMessageId().equals(report.originalMessageId())
                    && before.originalEndToEndId().equals(report.originalEndToEndId())
                    && before.transactionStatus() == report.transactionStatus()
                    && Objects.equals(before.statusReason(), report.statusReason());
        } catch (JacksonException e) {
            return false;
        }
    }

    private Handled duplicate(InboundMessageLog.Entry entry) {
        return new Handled(Result.DUPLICATE, entry.paymentId(), stateOf(entry.paymentId()), "already received: " + entry.outcome());
    }

    private PaymentState stateOf(UUID paymentId) {
        return paymentId == null ? null : payments.find(paymentId).map(Payment::state).orElse(null);
    }

    private static Optional<UUID> parseUuid(String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
