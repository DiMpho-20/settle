package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.paymentswitch.EnquiryResult;
import dev.settle.core.paymentswitch.PaymentSwitch;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Finds out what happened to payments whose outcome is unknown, by asking the beneficiary's bank.
 *
 * <p>Each sweep claims the payments that are due a check, moves the overdue ones to UNKNOWN and
 * sends a status enquiry for each. An answer is applied like any status report. "Never received"
 * reverses the payment, but only under the conditions in {@link #reverseIfNeverReceived}. No
 * answer changes nothing except when to ask again.
 */
@Component
public class PaymentResolver {

    private static final Logger log = LoggerFactory.getLogger(PaymentResolver.class);

    /** Settle's own reason code for a reversal based on the bank never having received the instruction. */
    static final String NOT_RECEIVED = "NOT_RECEIVED";

    private final PaymentRepository payments;
    private final PaymentSwitch paymentSwitch;
    private final StatusReportHandler reports;
    private final PaymentOutcomes outcomes;
    private final TransactionRunner tx;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final ResolutionProperties properties;
    private final PaymentContext context;
    private final Clock clock;

    PaymentResolver(PaymentRepository payments, PaymentSwitch paymentSwitch, StatusReportHandler reports,
                    PaymentOutcomes outcomes, TransactionRunner tx, AccountGate accounts, InTransitGate gate,
                    ResolutionProperties properties, PaymentContext context, Clock clock) {
        // Otherwise a send could still be waiting for its answer when "never received" is believed.
        if (properties.clockSkewMargin().compareTo(paymentSwitch.requestTimeout()) < 0) {
            throw new IllegalArgumentException(
                    "settle.resolution.clock-skew-margin must be at least settle.switch.request-timeout");
        }
        this.payments = payments;
        this.paymentSwitch = paymentSwitch;
        this.reports = reports;
        this.outcomes = outcomes;
        this.tx = tx;
        this.accounts = accounts;
        this.gate = gate;
        this.properties = properties;
        this.context = context;
        this.clock = clock;
    }

    /** Checks one batch of due payments and returns how many it claimed. */
    public int sweep() {
        List<UUID> claimed = tx.run(status -> claim(clock.instant()));
        // No transaction is open while waiting for other banks.
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (UUID paymentId : claimed) {
                executor.execute(() -> context.resume("settle.payment.enquiry", paymentId, () -> {
                    try {
                        enquire(paymentId);
                    } catch (RuntimeException e) {
                        log.error("Resolving payment {} failed; it stays due for another check", paymentId, e);
                    }
                }));
            }
        }
        return claimed.size();
    }

    /**
     * Takes due payments and schedules their next check before anything is sent. That schedule is
     * also the claim: if this process dies now, the payment simply comes due again.
     */
    private List<UUID> claim(Instant now) {
        List<Payment> due = payments.lockDue(now, properties.batchSize());
        for (Payment payment : due) {
            int enquiry = payment.enquiryCount() + 1;
            payments.scheduleEnquiry(payment.id(), enquiry, now.plus(properties.delayAfter(enquiry)));
            switch (payment.state()) {
                case ROUTED -> payments.transition(payment.id(), PaymentState.ROUTED, PaymentState.UNKNOWN,
                        "no final status report before the deadline", null, null);
                case ACCEPTED -> {
                    // Without a stored instruction nothing was sent, so there is nothing to ask:
                    // the outbox still has it to send, or an operator has a dead letter.
                    if (paymentSwitch.hasInstruction(payment.id())) {
                        payments.transition(payment.id(), PaymentState.ACCEPTED, PaymentState.UNKNOWN,
                                "no delivery outcome recorded before the deadline", null, null);
                    }
                }
                default -> { }
            }
        }
        return due.stream().map(Payment::id).toList();
    }

    private void enquire(UUID paymentId) {
        // Taken before the question is sent: the answer can only describe a later moment.
        Instant askedAt = clock.instant();
        paymentSwitch.enquire(paymentId, askedAt).ifPresent(result -> {
            switch (result.outcome()) {
                case ANSWERED -> reports.handle(paymentSwitch.participantOf(paymentId), result.report(), result.payload());
                case NOT_RECEIVED -> accounts.enterRefund(payments.find(paymentId).orElseThrow().payer(),
                        () -> gate.enter(() -> tx.run(status -> reverseIfNeverReceived(paymentId, askedAt))));
                case INVALID_ANSWER, HTTP_ERROR, TIMEOUT, CONNECTION_ERROR, TOO_LARGE -> { }
            }
        });
    }

    /**
     * Reverses a payment whose instruction the bank says it never received, if that is proof that
     * the beneficiary will not be credited:
     *
     * <ul>
     *   <li>The question was asked after the instruction expired, allowing for clock skew. Before
     *       that the instruction could still be on its way and be credited after the refund.
     *   <li>The bank never showed that it has the instruction, by acknowledging it or reporting on
     *       it. If it did, its statements contradict each other and none is safe to act on; the
     *       payment stays UNKNOWN for an operator.
     * </ul>
     */
    private boolean reverseIfNeverReceived(UUID paymentId, Instant askedAt) {
        Payment payment = payments.lock(paymentId).orElseThrow();
        if (payment.state() != PaymentState.UNKNOWN) {
            return false; // a status report arrived while we were asking
        }
        Optional<Instant> conclusive = paymentSwitch.expiryOf(paymentId).map(e -> e.plus(properties.clockSkewMargin()));
        if (conclusive.isEmpty() || askedAt.isBefore(conclusive.get())) {
            log.info("Payment {} not received yet, but its instruction may still arrive", paymentId);
            // Ask again as soon as the answer can settle it, so the payer does not wait out a longer delay.
            conclusive.ifPresent(instant -> payments.checkNoLaterThan(paymentId, instant));
            return false;
        }
        if (paymentSwitch.wasReceived(paymentId)) {
            log.warn("Payment {} was received by {}, which now says it never received it; not reversing",
                    paymentId, payment.beneficiary().bankCode());
            return false;
        }
        outcomes.reverse(payment, NOT_RECEIVED, "never received by " + payment.beneficiary().bankCode(),
                "enquiry after expiry: never received by " + payment.beneficiary().bankCode());
        log.info("Payment {} REVERSED: never received", paymentId);
        return true;
    }
}
