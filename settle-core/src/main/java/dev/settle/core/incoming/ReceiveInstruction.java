package dev.settle.core.incoming;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.incoming.IncomingPayment.State;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.payments.AccountGate;
import dev.settle.core.payments.ClearingCycles;
import dev.settle.core.payments.InTransitGate;
import dev.settle.core.payments.InternalAccounts;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.messages.CorrelationId;
import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.StatusReason;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Takes an instruction from another bank to credit a customer, at most once, and answers it.
 *
 * <p>Checking, crediting and storing the answer are one transaction. If the bank gets no answer it does
 * not know which of two things happened, and both are safe: nothing was stored, and sending the message
 * again is the first time; or it was, and the bank gets the answer it missed.
 *
 * <p>An instruction that arrives at or after its expiry is never credited. That lets a bank give its
 * customer the money back once it hears "never received" after the expiry, see {@link #statusOf}.
 */
@Service
public class ReceiveInstruction {

    static final String ENTRY_TYPE = "INCOMING_CREDITED";
    /** Two messages with one reference can meet. The loser starts again and then sees the winner. */
    private static final int MAX_ATTEMPTS = 3;
    private static final Logger log = LoggerFactory.getLogger(ReceiveInstruction.class);

    private record Rejection(String code, String reason) {}

    /** @param repeated whether it had been decided before, for another copy of the message */
    private record Decision(IncomingPayment payment, boolean repeated) {}

    private final IncomingPaymentRepository payments;
    private final ParticipantRegistry participants;
    private final InternalAccounts internalAccounts;
    private final Ledger ledger;
    private final ClearingCycles cycles;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final TransactionRunner tx;
    private final FaultPoints faults;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final JsonMapper json;

    ReceiveInstruction(IncomingPaymentRepository payments, ParticipantRegistry participants, InternalAccounts internalAccounts,
                       Ledger ledger, ClearingCycles cycles, AccountGate accounts, InTransitGate gate, TransactionRunner tx,
                       FaultPoints faults, MeterRegistry metrics, Clock clock, JsonMapper json) {
        this.payments = payments;
        this.participants = participants;
        this.internalAccounts = internalAccounts;
        this.ledger = ledger;
        this.cycles = cycles;
        this.accounts = accounts;
        this.gate = gate;
        this.tx = tx;
        this.faults = faults;
        this.metrics = metrics;
        this.clock = clock;
        this.json = json;
    }

    /**
     * @param payload the raw message, kept for audit
     * @throws InvalidInstructionException if the message cannot be an instruction to Settle; nothing is stored
     * @throws MessageIdReusedException if the bank used the id before for something else
     */
    public IncomingPayment receive(String participantCode, CreditTransferInstruction message, String payload) {
        Instruction instruction = Instruction.read(message, participantCode, participants.ownBankCode());
        try {
            Decision decision = decideOnce(participantCode, instruction, payload);
            IncomingPayment payment = decision.payment();
            count(decision.repeated() ? "REPEATED" : payment.state().name());
            log.info("Instruction {} from {} {} {} as incoming payment {}{}", payment.messageId(), participantCode,
                    decision.repeated() ? "came again; it was" : "is", payment.state(), payment.id(),
                    payment.reasonCode() == null ? "" : ": " + payment.reasonCode());
            return payment;
        } catch (MessageIdReusedException e) {
            // Whatever the attempt had done is rolled back. The message itself is kept.
            payments.find(participantCode, instruction.messageId())
                    .ifPresent(first -> payments.recordReuse(first.payment().id(), payload));
            count("REUSED_ID");
            log.warn("Refused an instruction from {}: {}", participantCode, e.getMessage());
            throw e;
        }
    }

    private Decision decideOnce(String participantCode, Instruction instruction, String payload) {
        Optional<IncomingPayment> before = answeredBefore(participantCode, instruction, payload);
        if (before.isPresent()) {
            return new Decision(before.get(), true);
        }
        Optional<Account> customer = customerWith(instruction.creditorAccount());
        for (int attempt = 1; ; attempt++) {
            try {
                return decide(participantCode, instruction, payload, customer, null);
            } catch (DuplicateKeyException | LedgerException e) {
                // The reference was credited in another message meanwhile, or the ledger rolled the credit back.
                if (e instanceof LedgerException refused && refused.reason() == LedgerException.Reason.AMOUNT_OUT_OF_RANGE) {
                    return decide(participantCode, instruction, payload, customer,
                            new Rejection(StatusReason.AMOUNT_NOT_ALLOWED, "the account cannot hold this amount"));
                }
                if (e instanceof LedgerException refused && refused.reason() == LedgerException.Reason.ACCOUNT_CLOSED) {
                    return decide(participantCode, instruction, payload, customer,
                            new Rejection(StatusReason.ACCOUNT_CLOSED, "the account is closed"));
                }
                if (attempt == MAX_ATTEMPTS || e instanceof LedgerException) {
                    throw e;
                }
            }
        }
    }

    /**
     * What became of the message. Empty means that it has not been received, and that it will never be
     * credited if its expiry has passed: this waits for a message that is just being decided, and one
     * that comes later is late.
     */
    public Optional<IncomingPayment> statusOf(String participantCode, String messageId) {
        return tx.run(status -> {
            payments.lockMessage(participantCode, messageId);
            return payments.find(participantCode, messageId).map(IncomingPaymentRepository.Stored::payment);
        });
    }

    private Optional<IncomingPayment> answeredBefore(String participantCode, Instruction instruction, String payload) {
        return payments.find(participantCode, instruction.messageId()).map(stored -> {
            if (!payload.equals(stored.payload()) && !instruction.asksForTheSameAs(read(stored))) {
                throw new MessageIdReusedException(instruction.messageId());
            }
            return stored.payment();
        });
    }

    private Instruction read(IncomingPaymentRepository.Stored stored) {
        try {
            return Instruction.read(json.readValue(stored.payload(), CreditTransferInstruction.class),
                    stored.payment().participantCode(), participants.ownBankCode());
        } catch (JacksonException e) {
            throw new IllegalStateException("stored instruction " + stored.payment().id() + " cannot be read", e);
        }
    }

    /** @param rejection set if it is already known that the ledger refuses the credit */
    private Decision decide(String participantCode, Instruction instruction, String payload, Optional<Account> customer,
                                   Rejection rejection) {
        // The amount that a bank owes Settle is one row for all of its payments, like the money in transit.
        Supplier<Decision> work = () -> gate.enter(() -> tx.run(status -> {
            payments.lockMessage(participantCode, instruction.messageId());
            // A copy of the message can have been decided while this one waited.
            Optional<IncomingPayment> before = answeredBefore(participantCode, instruction, payload);
            if (before.isPresent()) {
                return new Decision(before.get(), true);
            }
            Rejection refused = rejection == null ? reasonToReject(participantCode, instruction, customer) : rejection;
            IncomingPayment payment = refused == null ? credit(participantCode, instruction, payload, customer.orElseThrow())
                    : reject(participantCode, instruction, payload, customer, refused);
            faults.reach(FaultPoints.Point.BEFORE_INCOMING_COMMIT);
            return new Decision(payment, false);
        }));
        return customer.isEmpty() ? work.get() : accounts.enter(customer.get().id(), null, work);
    }

    private Rejection reasonToReject(String participantCode, Instruction instruction, Optional<Account> customer) {
        if (instruction.expiredAt(clock.instant())) {
            return new Rejection(StatusReason.EXPIRED, "arrived after " + instruction.expiresAt());
        }
        if (customer.isEmpty()) {
            return new Rejection(StatusReason.INCORRECT_ACCOUNT_NUMBER, "no such account at " + participants.ownBankCode());
        }
        if (!customer.get().currency().equals(instruction.amount().currency())) {
            return new Rejection(StatusReason.CURRENCY_NOT_ALLOWED, "the account is not in " + instruction.amount().currency());
        }
        return payments.creditedIn(participantCode, instruction.endToEndId())
                .map(message -> new Rejection(StatusReason.DUPLICATE,
                        "reference " + instruction.endToEndId() + " was already credited in message " + message))
                .orElse(null);
    }

    private IncomingPayment credit(String participantCode, Instruction instruction, String payload, Account customer) {
        var currency = customer.currency();
        UUID id = UUID.randomUUID();
        ledger.awaitUnlocked(customer.id());
        // Before the ledger locks its accounts: settlement takes the cycle and then the accounts too.
        ClearingCycles.Clearing clearing = cycles.clearNow(currency);
        JournalEntryId entry = ledger.post(JournalEntryRequest.builder(ENTRY_TYPE, currency)
                .reference("incoming:" + id)
                .description("from " + participantCode)
                .debit(internalAccounts.dueFrom(participantCode, currency), instruction.amount().minorUnits())
                .credit(customer.id(), instruction.amount().minorUnits())
                .build());
        IncomingPayment payment = payment(id, participantCode, instruction, State.CREDITED, null, clearing.clearedAt(),
                entry.value(), clearing.cycleId());
        payments.insert(payment, customer.id().value(), payload, MDC.get(CorrelationId.LOG_KEY));
        return payment;
    }

    private IncomingPayment reject(String participantCode, Instruction instruction, String payload, Optional<Account> customer,
                                   Rejection rejection) {
        IncomingPayment payment = payment(UUID.randomUUID(), participantCode, instruction, State.REJECTED, rejection,
                clock.instant().truncatedTo(ChronoUnit.MICROS), null, null);
        payments.insert(payment, customer.map(account -> account.id().value()).orElse(null), payload, MDC.get(CorrelationId.LOG_KEY));
        return payment;
    }

    private static IncomingPayment payment(UUID id, String participantCode, Instruction instruction, State state,
                                           Rejection rejection, Instant decidedAt, Long entry, Long cycle) {
        return new IncomingPayment(id, participantCode, instruction.messageId(), instruction.endToEndId(), state,
                instruction.creditorAccount(), instruction.amount().minorUnits(), instruction.amount().currency().getCurrencyCode(),
                instruction.debtorName(), instruction.debtorAccount(), instruction.reference(), instruction.expiresAt(),
                rejection == null ? null : rejection.code(), rejection == null ? null : rejection.reason(),
                "RPT-" + UUID.randomUUID(), decidedAt, entry, cycle);
    }

    /** Settle's own accounts have codes too, and must not be reachable from outside. */
    private Optional<Account> customerWith(String code) {
        return code.startsWith(PaymentService.CUSTOMER_ACCOUNT_PREFIX) ? ledger.accountByCode(code) : Optional.empty();
    }

    private void count(String result) {
        metrics.counter("settle.incoming.instructions", "result", result).increment();
    }
}
