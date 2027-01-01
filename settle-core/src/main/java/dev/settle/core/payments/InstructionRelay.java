package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.faults.FaultPoints.Point;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.outbox.OutboxEvent;
import dev.settle.core.outbox.OutboxProperties;
import dev.settle.core.paymentswitch.DeliveryResult;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.paymentswitch.PaymentSwitch;
import dev.settle.messages.CreditTransferInstruction;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Delivers the instructions that accepted payments put in the outbox, at least once.
 *
 * <p>Each attempt is: claim the event (one short transaction), send with no transaction open, then
 * record the result on the event and the payment together. A crash in between leaves the event
 * claimed; it comes due again when the claim's lease runs out, and is sent again under the same
 * message id, which the bank recognises.
 *
 * <p>The first failure moves the payment to UNKNOWN, so {@link PaymentResolver} asks about it
 * while this class keeps resending. Both stop at the instruction's expiry: resending would be
 * refused, and a new instruction could pay the beneficiary twice.
 */
@Component
public class InstructionRelay implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(InstructionRelay.class);

    private final PaymentRepository payments;
    private final Outbox outbox;
    private final PaymentSwitch paymentSwitch;
    private final ParticipantRegistry participants;
    private final Ledger ledger;
    private final TransactionRunner tx;
    private final OutboxProperties properties;
    private final ResolutionProperties resolution;
    private final FaultPoints faults;
    private final PaymentContext context;
    private final Clock clock;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    InstructionRelay(PaymentRepository payments, Outbox outbox, PaymentSwitch paymentSwitch,
                     ParticipantRegistry participants, Ledger ledger, TransactionRunner tx, OutboxProperties properties,
                     ResolutionProperties resolution, FaultPoints faults, PaymentContext context, Clock clock) {
        if (properties.claimLease().compareTo(paymentSwitch.requestTimeout()) <= 0) {
            throw new IllegalArgumentException("settle.outbox.claim-lease must be longer than settle.switch.request-timeout");
        }
        this.payments = payments;
        this.outbox = outbox;
        this.paymentSwitch = paymentSwitch;
        this.participants = participants;
        this.ledger = ledger;
        this.tx = tx;
        this.properties = properties;
        this.resolution = resolution;
        this.faults = faults;
        this.context = context;
        this.clock = clock;
    }

    /**
     * Sends the payment's event as soon as the current transaction commits. This only saves the
     * wait for the next poll: if it never runs, {@link #poll} finds the event.
     */
    void sendAfterCommit(UUID paymentId) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                executor.execute(() -> {
                    faults.reach(Point.AFTER_ACCEPT_COMMIT);
                    tx.run(status -> outbox.claimFor(paymentId, clock.instant())).ifPresent(event -> attempt(event));
                });
            }
        });
    }

    /** Sends one batch of due events and returns how many it claimed. */
    public int poll() {
        List<OutboxEvent> claimed = tx.run(status -> outbox.claim(clock.instant()));
        try (var batch = Executors.newVirtualThreadPerTaskExecutor()) {
            claimed.forEach(event -> batch.execute(() -> attempt(event)));
        }
        return claimed.size();
    }

    private void attempt(OutboxEvent event) {
        context.resume("settle.outbox.attempt", event.paymentId(), () -> deliverOrRetry(event));
    }

    private void deliverOrRetry(OutboxEvent event) {
        try {
            deliver(event);
        } catch (RuntimeException e) {
            // Nothing is known to have been sent, for example because the instruction could not be
            // built. If something was, the message id protects the next attempt.
            log.error("Attempt {} to send payment {} failed", event.attempts(), event.paymentId(), e);
            tx.run(status -> retryOrGiveUp(event, Optional.empty(), e.toString()));
        }
    }

    private void deliver(OutboxEvent event) {
        UUID paymentId = event.paymentId();
        if (paymentSwitch.wasReceived(paymentId)) {
            // An earlier attempt got through, but we stopped before recording it, or a report overtook us.
            tx.run(status -> recordDelivered(event, "instruction was already received"));
            return;
        }
        Optional<Instant> expiry = paymentSwitch.expiryOf(paymentId);
        if (expiry.isPresent() && !clock.instant().isBefore(expiry.get())) {
            tx.run(status -> {
                leaveAccepted(event, "instruction expired without an acknowledgement");
                return outbox.dead(event, clock.instant(), "expired without an acknowledgement");
            });
            return;
        }

        Payment payment = payments.find(paymentId).orElseThrow();
        faults.reach(Point.BEFORE_SEND);
        DeliveryResult result = paymentSwitch.dispatch(paymentId, payment.beneficiary().bankCode(),
                messageId -> instruction(messageId, payment));
        faults.reach(Point.AFTER_ATTEMPT_RECORDED);
        if (result.delivered()) {
            tx.run(status -> recordDelivered(event, "instruction " + result.messageId() + " acknowledged"));
        } else {
            tx.run(status -> {
                leaveAccepted(event, "instruction " + result.messageId() + " not acknowledged: " + result.outcome());
                String error = result.outcome() + (result.detail() == null ? "" : ": " + result.detail());
                return retryOrGiveUp(event, paymentSwitch.expiryOf(paymentId), error);
            });
        }
    }

    /**
     * Marks the event delivered and moves a waiting payment to ROUTED. Matches no payment row if a
     * status report already moved it on: that is fine.
     */
    private boolean recordDelivered(OutboxEvent event, String cause) {
        if (!outbox.delivered(event, clock.instant())) {
            return false; // another relay took over this event and owns its result
        }
        Instant deadline = clock.instant().plus(resolution.deadline(
                payments.find(event.paymentId()).map(Payment::instructionLifetime).orElse(null)));
        return payments.transition(event.paymentId(), PaymentState.ACCEPTED, PaymentState.ROUTED, cause, null, null, deadline)
                || payments.transition(event.paymentId(), PaymentState.UNKNOWN, PaymentState.ROUTED, cause, null, null, deadline);
    }

    /** After a send without an answer the outcome is unknown, even though we keep trying. */
    private void leaveAccepted(OutboxEvent event, String cause) {
        payments.transition(event.paymentId(), PaymentState.ACCEPTED, PaymentState.UNKNOWN, cause, null, null, clock.instant());
    }

    private boolean retryOrGiveUp(OutboxEvent event, Optional<Instant> expiry, String error) {
        Instant now = clock.instant();
        Instant next = now.plus(properties.delayAfter(event.attempts()));
        if (event.isLastAttempt()) {
            log.warn("Giving up on payment {} after {} attempts: {}", event.paymentId(), event.attempts(), error);
            return outbox.dead(event, now, "gave up after " + event.attempts() + " attempts: " + error);
        }
        if (expiry.isPresent() && !next.isBefore(expiry.get())) {
            log.warn("Giving up on payment {}: its instruction expires before the next attempt", event.paymentId());
            return outbox.dead(event, now, "expires before the next attempt: " + error);
        }
        return outbox.retryAt(event, next, error);
    }

    private CreditTransferInstruction instruction(UUID messageId, Payment payment) {
        Instant now = clock.instant();
        var payer = ledger.account(payment.payer());
        int digits = payment.amount().currency().getDefaultFractionDigits();
        return new CreditTransferInstruction(
                messageId.toString(),
                now,
                payment.id().toString(),
                BigDecimal.valueOf(payment.amount().minorUnits(), digits).toPlainString(),
                payment.amount().currency().getCurrencyCode(),
                payer.name(),
                payer.code(),
                participants.ownBankCode(),
                payment.beneficiary().name(),
                payment.beneficiary().accountNumber(),
                payment.beneficiary().bankCode(),
                payment.reference(),
                now.plus(resolution.lifetime(payment.instructionLifetime())));
    }

    @Override
    public void destroy() {
        executor.shutdown();
    }
}
