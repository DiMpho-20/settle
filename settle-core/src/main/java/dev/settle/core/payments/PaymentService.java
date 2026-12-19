package dev.settle.core.payments;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.ledger.PostingResult;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * Owns the payment lifecycle. For an on-us transfer everything happens in one transaction: the
 * payment is recorded as RECEIVED, the ledger entry is posted, and the payment moves to COMPLETED,
 * or to REJECTED with no ledger effect if the payer lacks funds.
 */
@Service
public class PaymentService {

    static final String ON_US_ENTRY_TYPE = "ON_US_TRANSFER";

    private final PaymentRepository payments;
    private final Ledger ledger;
    private final TransactionRunner tx;

    public PaymentService(PaymentRepository payments, Ledger ledger, TransactionRunner tx) {
        this.payments = payments;
        this.ledger = ledger;
        this.tx = tx;
    }

    public Payment submitOnUs(SubmitPayment command) {
        return tx.run(status -> {
            validateAccounts(command);
            UUID id = UUID.randomUUID();
            payments.insert(id, command);

            PostingResult result = ledger.tryPost(JournalEntryRequest.builder(ON_US_ENTRY_TYPE, command.amount().currency())
                    .reference("payment:" + id)
                    .description(command.reference())
                    // Customer accounts are liabilities: debit the payer, credit the payee.
                    .debit(command.payer(), command.amount().minorUnits())
                    .credit(command.payee(), command.amount().minorUnits())
                    .build());

            switch (result) {
                case PostingResult.Posted posted ->
                        payments.transition(id, PaymentState.RECEIVED, PaymentState.COMPLETED, "ledger entry posted",
                                posted.entryId(), null);
                case PostingResult.Rejected rejected ->
                        payments.transition(id, PaymentState.RECEIVED, PaymentState.REJECTED, rejected.message(),
                                null, rejected.reason().name());
            }
            return payments.find(id).orElseThrow();
        });
    }

    public Optional<Payment> find(UUID id) {
        return payments.find(id);
    }

    private void validateAccounts(SubmitPayment command) {
        for (AccountId id : new AccountId[] {command.payer(), command.payee()}) {
            Account account;
            try {
                account = ledger.account(id);
            } catch (LedgerException e) {
                throw new PaymentValidationException("account " + id + " does not exist");
            }
            if (account.type() != AccountType.LIABILITY) {
                throw new PaymentValidationException("account " + id + " is not a customer account");
            }
            if (!account.currency().equals(command.amount().currency())) {
                throw new PaymentValidationException(
                        "account " + id + " is in " + account.currency() + ", not " + command.amount().currency());
            }
        }
    }
}
