package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.paymentswitch.DeliveryResult;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.paymentswitch.PaymentSwitch;
import dev.settle.messages.CreditTransferInstruction;
import java.math.BigDecimal;
import java.time.Instant;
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
 * Hands accepted off-us payments to the switch and records {@code ACCEPTED -> ROUTED} once the
 * beneficiary bank acknowledges the instruction.
 *
 * <p>Routing starts only after the accepting transaction commits, so the bank is never told
 * about a payment that then rolls back. The cost is the gap described in
 * docs/design/off-us-payments.md: a crash or failed send leaves the payment ACCEPTED until
 * Phase 6 adds the outbox.
 */
@Component
public class OffUsRouter implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(OffUsRouter.class);

    private final PaymentRepository payments;
    private final PaymentSwitch paymentSwitch;
    private final ParticipantRegistry participants;
    private final Ledger ledger;
    private final TransactionRunner tx;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    OffUsRouter(PaymentRepository payments, PaymentSwitch paymentSwitch, ParticipantRegistry participants,
                Ledger ledger, TransactionRunner tx) {
        this.payments = payments;
        this.paymentSwitch = paymentSwitch;
        this.participants = participants;
        this.ledger = ledger;
        this.tx = tx;
    }

    /** Routes the payment in the background once the current transaction commits. */
    void routeAfterCommit(UUID paymentId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    submit(paymentId);
                }
            });
        } else {
            submit(paymentId);
        }
    }

    private void submit(UUID paymentId) {
        executor.execute(() -> {
            try {
                route(paymentId);
            } catch (RuntimeException e) {
                log.error("Routing payment {} failed", paymentId, e);
            }
        });
    }

    /**
     * Sends the payment's instruction and, if the bank acknowledges it, moves the payment to
     * ROUTED. Does nothing unless the payment is an off-us payment in ACCEPTED. Returns the
     * delivery result, or empty if nothing was sent.
     */
    public Optional<DeliveryResult> route(UUID paymentId) {
        Payment payment = payments.find(paymentId).orElseThrow();
        if (payment.state() != PaymentState.ACCEPTED || !payment.isOffUs()) {
            return Optional.empty();
        }
        DeliveryResult result = paymentSwitch.dispatch(paymentId, payment.beneficiary().bankCode(),
                messageId -> instruction(messageId, payment));
        if (result.delivered()) {
            // Matches no row if a status report already moved the payment on: that is fine.
            tx.run(status -> payments.transition(paymentId, PaymentState.ACCEPTED, PaymentState.ROUTED,
                    "instruction " + result.messageId() + " acknowledged", null, null));
        }
        return Optional.of(result);
    }

    private CreditTransferInstruction instruction(UUID messageId, Payment payment) {
        var payer = ledger.account(payment.payer());
        int digits = payment.amount().currency().getDefaultFractionDigits();
        return new CreditTransferInstruction(
                messageId.toString(),
                Instant.now(),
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
                null);
    }

    @Override
    public void destroy() {
        executor.shutdown();
    }
}
