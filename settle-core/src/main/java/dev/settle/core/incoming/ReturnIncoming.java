package dev.settle.core.incoming;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.AccountGate;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.InTransitGate;
import dev.settle.core.payments.OperatorAction.Justification;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.PaymentState;
import dev.settle.core.payments.RepairNotAllowedException;
import dev.settle.core.payments.SubmitPayment;
import java.time.Instant;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Sends a payment back that another bank made by mistake and that was credited already.
 *
 * <p>The credit stays as it is, because it happened. The return is a payment of its own from the
 * customer to the account the money came from, so nothing about it is special: it needs the money to be
 * there, it waits for evidence when the bank is silent, and if the bank refuses it the customer has the
 * money again. A return that failed like that can be tried again; one that is under way or done cannot
 * (V34 checks it too).
 */
@Service
public class ReturnIncoming {

    private static final Logger log = LoggerFactory.getLogger(ReturnIncoming.class);
    private static final int LONGEST_REFERENCE = 140;

    public enum State {
        /** The money has left the customer, and the other bank has not confirmed it. */
        PENDING,
        RETURNED,
        /** No money moved in the end. */
        FAILED;

        static State of(PaymentState payment) {
            return switch (payment) {
                case CLEARED, SETTLED, COMPLETED -> RETURNED;
                case REJECTED, REVERSED -> FAILED;
                case RECEIVED, ACCEPTED, ROUTED, UNKNOWN -> PENDING;
            };
        }
    }

    /** @param failure the reason code of the payment if it failed */
    public record Return(UUID paymentId, State state, String failure, String requestedBy, String reason, Instant requestedAt) {}

    private final IncomingPaymentRepository incoming;
    private final PaymentService payments;
    private final Ledger ledger;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final TransactionRunner tx;

    ReturnIncoming(IncomingPaymentRepository incoming, PaymentService payments, Ledger ledger, AccountGate accounts, InTransitGate gate,
                   TransactionRunner tx) {
        this.incoming = incoming;
        this.payments = payments;
        this.ledger = ledger;
        this.accounts = accounts;
        this.gate = gate;
        this.tx = tx;
    }

    /**
     * Takes the places that a return of this payment needs before {@code work} begins its transaction, so
     * that waiting for them holds no connection. Empty if there is no such incoming payment.
     */
    public <T> Optional<T> enter(UUID incomingId, Supplier<T> work) {
        return incoming.find(incomingId).map(original -> ledger.accountByCode(original.creditorAccount())
                .map(customer -> accounts.enter(customer.id(), null, () -> gate.enter(work))).orElseGet(work));
    }

    /**
     * Returns the whole amount. Call it within {@link #enter}. Empty if there is no such incoming payment.
     *
     * @throws RepairNotAllowedException if it was never credited, or is being or has been returned
     */
    public Optional<Return> request(UUID incomingId, Justification by) {
        Optional<IncomingPayment> found = incoming.find(incomingId);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        IncomingPayment original = found.get();
        if (original.state() == IncomingPayment.State.REJECTED) {
            throw new RepairNotAllowedException("it was never credited, so there is nothing to return");
        }
        if (original.debtorAccount() == null) {
            throw new RepairNotAllowedException(original.participantCode() + " did not say which account it came from");
        }
        Account customer = ledger.accountByCode(original.creditorAccount()).orElseThrow();
        String reference = "Return of " + original.endToEndId();
        SubmitPayment command = SubmitPayment.offUs(customer.id(),
                new Beneficiary(original.participantCode(), original.debtorAccount(), original.debtorName()),
                Money.of(original.minorUnits(), Currency.getInstance(original.currency())),
                reference.substring(0, Math.min(reference.length(), LONGEST_REFERENCE)));
        return Optional.of(tx.run(status -> {
            incoming.lock(incomingId);
            incoming.returns(incomingId).stream().filter(earlier -> earlier.state() != State.FAILED).findFirst().ifPresent(earlier -> {
                throw new RepairNotAllowedException(earlier.state() == State.RETURNED ? "it was returned already" : "it is being returned already");
            });
            Payment payment = payments.submit(command);
            incoming.insertReturn(incomingId, payment.id(), by.operator().trim(), by.reason().trim());
            log.info("Incoming payment {} is returned as payment {} by operator {}", incomingId, payment.id(), by.operator());
            return incoming.returns(incomingId).getLast();
        }));
    }

    /** Every attempt, the first one first. */
    public List<Return> of(UUID incomingId) {
        return incoming.returns(incomingId);
    }
}
