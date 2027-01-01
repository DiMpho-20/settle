package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.outbox.OutboxEvent;
import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.paymentswitch.InboundMessageLog;
import dev.settle.core.paymentswitch.PaymentSwitch;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/**
 * What an operator can do when Settle stops by itself. Every action is refused if it could move
 * money twice, goes through the same ledger entries and transitions as automatic processing, and
 * commits together with a record of who did it and why.
 */
@Service
public class PaymentRepairs {

    private static final Logger log = LoggerFactory.getLogger(PaymentRepairs.class);

    /** Reason code on a payment reversed by a person. */
    static final String OPERATOR = "OPERATOR";

    public enum Resolution { CLEARED, REVERSED }

    public record DeadLetter(OutboxEvent event, PaymentState paymentState) {}

    /** {@code review} is null until someone has looked at the report. */
    public record ReportConflict(InboundMessageLog.Conflict report, OperatorAction review) {}

    private final PaymentRepository payments;
    private final PaymentOutcomes outcomes;
    private final PaymentSwitch paymentSwitch;
    private final InboundMessageLog inbound;
    private final Outbox outbox;
    private final OperatorActionLog actions;
    private final TransactionRunner tx;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final ResolutionProperties resolution;
    private final PaymentContext context;
    private final Clock clock;

    PaymentRepairs(PaymentRepository payments, PaymentOutcomes outcomes, PaymentSwitch paymentSwitch,
                   InboundMessageLog inbound, Outbox outbox, OperatorActionLog actions, TransactionRunner tx,
                   AccountGate accounts, InTransitGate gate,
                   ResolutionProperties resolution, PaymentContext context, Clock clock) {
        this.payments = payments;
        this.outcomes = outcomes;
        this.paymentSwitch = paymentSwitch;
        this.inbound = inbound;
        this.outbox = outbox;
        this.actions = actions;
        this.tx = tx;
        this.accounts = accounts;
        this.gate = gate;
        this.resolution = resolution;
        this.context = context;
        this.clock = clock;
    }

    public List<DeadLetter> deadLetters(int limit) {
        List<OutboxEvent> events = outbox.deadLetters(limit);
        Map<UUID, PaymentState> states = payments.states(events.stream().map(OutboxEvent::paymentId).toList());
        return events.stream().map(event -> new DeadLetter(event, states.get(event.paymentId())))
                .toList();
    }

    public List<ReportConflict> conflicts(int limit) {
        List<InboundMessageLog.Conflict> reports = inbound.conflicts(limit);
        Map<Long, OperatorAction> reviews = actions.reviewsOf(reports);
        return reports.stream().map(report -> new ReportConflict(report, reviews.get(report.id())))
                .toList();
    }

    public List<OperatorAction> actionsOn(UUID paymentId) {
        return actions.forPayment(paymentId);
    }

    /**
     * Queues a dead letter again. Refused once its instruction has expired: the bank would reject
     * it, and a fresh instruction could be paid as well as the first. Empty if there is no such event.
     */
    public Optional<OutboxEvent> retryDelivery(long eventId, Justification by) {
        return tx.run(status -> outbox.find(eventId).map(event -> {
            Payment payment = payments.lock(event.paymentId()).orElseThrow();
            if (!payment.state().isInFlight()) {
                throw new RepairNotAllowedException("payment is already " + payment.state());
            }
            boolean expired = paymentSwitch.expiryOf(payment.id()).map(e -> !clock.instant().isBefore(e)).orElse(false);
            if (expired) {
                throw new RepairNotAllowedException("the instruction has expired and the bank would refuse it; "
                        + "the payment is resolved by enquiry instead");
            }
            if (!outbox.revive(eventId, clock.instant())) {
                throw new RepairNotAllowedException("event " + eventId + " is not a dead letter");
            }
            actions.record(OperatorAction.Type.RETRY_DELIVERY, payment.id(), by);
            try (var ignored = context.about(payment.id())) {
                log.info("Delivery of payment {} retried by {}", payment.id(), by.operator());
            }
            return outbox.find(eventId).orElseThrow();
        }));
    }

    /**
     * Ends a payment on a person's word, for example after calling the bank. Allowed only while it
     * is UNKNOWN and only once its instruction can no longer arrive, so the bank cannot act after
     * the decision. A payment that Settle gave up on before it wrote an instruction can be refunded
     * at once, since no bank has heard of it. Empty if there is no such payment.
     */
    public Optional<Payment> resolve(UUID paymentId, Resolution to, Justification by) {
        Optional<Payment> found = payments.find(paymentId);
        if (found.isEmpty()) {
            return found;
        }
        Supplier<Optional<Payment>> work = () -> gate.enter(() -> endByHand(paymentId, to, by));
        return to == Resolution.REVERSED ? accounts.enterRefund(found.get().payer(), work) : work.get();
    }

    private Optional<Payment> endByHand(UUID paymentId, Resolution to, Justification by) {
        return tx.run(status -> payments.lock(paymentId).map(payment -> {
            if (to == Resolution.REVERSED && neverSent(payment)) {
                payments.transition(paymentId, PaymentState.ACCEPTED, PaymentState.UNKNOWN,
                        "given up without writing an instruction", null, null, clock.instant());
                payment = payments.find(paymentId).orElseThrow();
            }
            if (payment.state() != PaymentState.UNKNOWN) {
                throw new RepairNotAllowedException("only an UNKNOWN payment can be resolved by hand; this one is "
                        + payment.state());
            }
            Optional<Instant> settled = paymentSwitch.expiryOf(paymentId).map(e -> e.plus(resolution.clockSkewMargin()));
            if (settled.isPresent() && clock.instant().isBefore(settled.get())) {
                throw new RepairNotAllowedException("the instruction can still arrive until " + settled.get());
            }
            String cause = "resolved by operator " + by.operator().trim();
            switch (to) {
                case CLEARED -> {
                    outcomes.clear(payment, cause);
                    actions.record(OperatorAction.Type.CLEAR, paymentId, by);
                }
                case REVERSED -> {
                    outcomes.reverse(payment, OPERATOR, by.reason().trim(), cause);
                    actions.record(OperatorAction.Type.REVERSE, paymentId, by);
                }
            }
            try (var ignored = context.about(paymentId)) {
                log.warn("Payment {} {} by operator {}", paymentId, to, by.operator());
            }
            return payments.find(paymentId).orElseThrow();
        }));
    }

    /** The payment's row is locked, so no instruction can be written until this is decided (V22). */
    private boolean neverSent(Payment payment) {
        return payment.state() == PaymentState.ACCEPTED && !paymentSwitch.hasInstruction(payment.id())
                && outbox.forPayment(payment.id()).map(OutboxEvent::status).filter(OutboxEvent.Status.DEAD::equals).isPresent();
    }

    /** Like {@link #reviewConflict(String, Long, Justification)}, for an id that only one conflicting report has. */
    public Optional<OperatorAction> reviewConflict(String messageId, Justification by) {
        return reviewConflict(messageId, null, by);
    }

    /**
     * Notes that a person has dealt with a conflicting report. It moves no money: a wrong outcome
     * is corrected by a new payment, and an undecided one by a report the bank sends under a new id.
     * Empty if there is no such conflict.
     *
     * @param reportId Settle's number for the report; needed only if several have the same message id
     */
    public Optional<OperatorAction> reviewConflict(String messageId, Long reportId, Justification by) {
        List<InboundMessageLog.Conflict> reports = inbound.conflictsWithId(messageId).stream()
                .filter(report -> reportId == null || report.id() == reportId).toList();
        if (reports.size() > 1) {
            throw new RepairNotAllowedException(reports.size() + " conflicting reports have the id " + messageId
                    + "; add the reportId of the one you mean");
        }
        return reports.stream().findFirst().map(report -> {
            try {
                return tx.run(status -> {
                    actions.recordReview(report, by);
                    return actions.reviewOf(report).orElseThrow();
                });
            } catch (DuplicateKeyException e) {
                throw new RepairNotAllowedException("report " + messageId + " was already reviewed");
            }
        });
    }
}
