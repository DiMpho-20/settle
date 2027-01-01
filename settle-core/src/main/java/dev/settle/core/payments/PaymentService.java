package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.PostingResult;
import dev.settle.core.observability.PaymentContext;
import dev.settle.core.outbox.Outbox;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Owns the payment lifecycle.
 *
 * <ul>
 *   <li><b>On-us</b>: in one transaction the payment is recorded, the transfer posted, and the
 *       payment moves to COMPLETED, or to REJECTED with no ledger effect if funds are short.
 *   <li><b>Off-us</b>: in one transaction the payment is recorded and the payer's funds move to
 *       the in-transit account (ACCEPTED), and the outbox event that sends it is stored. Routing to the beneficiary's bank starts after commit ({@link InstructionRelay}).
 * </ul>
 */
@Service
public class PaymentService {

    static final String ON_US_ENTRY_TYPE = "ON_US_TRANSFER";
    static final String ACCEPTED_ENTRY_TYPE = "PAYMENT_ACCEPTED";
    public static final String CUSTOMER_ACCOUNT_PREFIX = "CUST-";

    private final PaymentRepository payments;
    private final Ledger ledger;
    private final InternalAccounts internalAccounts;
    private final ParticipantRegistry participants;
    private final TransactionRunner tx;
    private final Outbox outbox;
    private final InstructionRelay relay;
    private final FaultPoints faults;
    private final ResolutionProperties resolution;
    private final PaymentContext context;
    private final Clock clock;

    public PaymentService(PaymentRepository payments, Ledger ledger, InternalAccounts internalAccounts,
                          ParticipantRegistry participants, TransactionRunner tx, Outbox outbox,
                          InstructionRelay relay, FaultPoints faults,
                          ResolutionProperties resolution, PaymentContext context, Clock clock) {
        this.payments = payments;
        this.ledger = ledger;
        this.internalAccounts = internalAccounts;
        this.participants = participants;
        this.tx = tx;
        this.outbox = outbox;
        this.relay = relay;
        this.faults = faults;
        this.resolution = resolution;
        this.context = context;
        this.clock = clock;
    }

    /** Records a payment and moves the payer's money: completed on-us, or accepted into transit off-us. */
    public Payment submit(SubmitPayment command) {
        boolean onUs = command.beneficiary() == null;
        return context.submit(onUs ? "on-us" : "off-us",
                origin -> onUs ? submitOnUs(command, origin) : submitOffUs(command, origin));
    }

    private Payment submitOnUs(SubmitPayment command, PaymentContext.Origin origin) {
        return tx.run(status -> {
            validateCustomerAccount(command.payer(), command);
            validateCustomerAccount(command.payee(), command);
            UUID id = UUID.randomUUID();
            payments.insert(id, command, origin);

            PostingResult result = ledger.tryPost(JournalEntryRequest.builder(ON_US_ENTRY_TYPE, command.amount().currency())
                    .reference(PaymentRepository.reference(id))
                    .description(command.reference())
                    // Customer accounts are liabilities: debit the payer, credit the payee.
                    .debit(command.payer(), command.amount().minorUnits())
                    .credit(command.payee(), command.amount().minorUnits())
                    .build());
            record(id, result, PaymentState.COMPLETED, "ledger entry posted", null);
            return payments.find(id).orElseThrow();
        });
    }

    private Payment submitOffUs(SubmitPayment command, PaymentContext.Origin origin) {
        return tx.run(status -> {
            validateCustomerAccount(command.payer(), command);
            String bankCode = command.beneficiary().bankCode();
            if (bankCode.equals(participants.ownBankCode())) {
                throw new PaymentValidationException("beneficiary is held at this bank; use payeeAccountId");
            }
            if (participants.find(bankCode).isEmpty()) {
                throw new PaymentValidationException("unknown bank code " + bankCode);
            }
            UUID id = UUID.randomUUID();
            payments.insert(id, command, origin);

            ledger.awaitUnlocked(command.payer());
            PostingResult result = ledger.tryPost(JournalEntryRequest.builder(ACCEPTED_ENTRY_TYPE, command.amount().currency())
                    .reference(PaymentRepository.reference(id))
                    .description(command.reference())
                    .debit(command.payer(), command.amount().minorUnits())
                    .credit(internalAccounts.inTransit(command.amount().currency()), command.amount().minorUnits())
                    .build());
            record(id, result, PaymentState.ACCEPTED, "funds moved to in-transit", command.instructionLifetime());
            Payment payment = payments.find(id).orElseThrow();
            if (payment.state() == PaymentState.ACCEPTED) {
                outbox.append(id, clock.instant());
                relay.sendAfterCommit(id);
                faults.reach(FaultPoints.Point.BEFORE_ACCEPT_COMMIT);
            }
            return payment;
        });
    }

    public Optional<Payment> find(UUID id) {
        return payments.find(id);
    }

    /** Whether money of this account is on its way to another bank and could still come back. */
    public boolean hasMoneyInTransit(AccountId payer) {
        return payments.hasMoneyInTransit(payer);
    }

    /** How many payments this account has made since then, whatever became of them. */
    public long countSince(AccountId payer, Instant since) {
        return payments.countSince(payer, since);
    }

    private void record(UUID id, PostingResult result, PaymentState onSuccess, String cause, Duration lifetime) {
        switch (result) {
            case PostingResult.Posted posted ->
                    payments.transition(id, PaymentState.RECEIVED, onSuccess, cause, posted.entryId(), null,
                            onSuccess.isInFlight() ? clock.instant().plus(resolution.deadline(lifetime)) : null);
            case PostingResult.Rejected rejected ->
                    payments.transition(id, PaymentState.RECEIVED, PaymentState.REJECTED, rejected.message(),
                            null, rejected.reason().name());
        }
    }

    /**
     * Customer accounts are liability accounts opened with the CUST- code prefix. Internal accounts
     * (in-transit, due-to, funding) can never be used directly by a payment or a deposit.
     */
    public static void requireCustomerAccount(Account account) {
        if (account.type() != AccountType.LIABILITY || !account.code().startsWith(CUSTOMER_ACCOUNT_PREFIX)) {
            throw new PaymentValidationException("account " + account.id() + " is not a customer account");
        }
    }

    private void validateCustomerAccount(AccountId id, SubmitPayment command) {
        Account account;
        try {
            account = ledger.account(id);
        } catch (LedgerException e) {
            throw new PaymentValidationException("account " + id + " does not exist");
        }
        requireCustomerAccount(account);
        if (!account.currency().equals(command.amount().currency())) {
            throw new PaymentValidationException(
                    "account " + id + " is in " + account.currency() + ", not " + command.amount().currency());
        }
    }
}
