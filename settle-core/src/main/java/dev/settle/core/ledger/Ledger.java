package dev.settle.core.ledger;

import dev.settle.core.ledger.LedgerException.Reason;
import dev.settle.core.ledger.LedgerRepository.LockedBalance;
import java.util.Currency;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The ledger's public API. Every method that writes runs in its own transaction, so a journal
 * entry, its postings and the balance updates commit together or not at all.
 */
@Service
public class Ledger {

    private final LedgerRepository repository;
    private final TransactionTemplate tx;

    public Ledger(LedgerRepository repository, TransactionTemplate tx) {
        this.repository = repository;
        this.tx = tx;
    }

    public Account openAccount(String code, String name, AccountType type, Currency currency) {
        try {
            return tx.execute(status -> repository.insertAccount(code, name, type, currency));
        } catch (DuplicateKeyException e) {
            throw new LedgerException(Reason.DUPLICATE_ACCOUNT_CODE, "Account code already exists: " + code, e);
        }
    }

    public Account account(AccountId id) {
        return repository.findAccount(id).orElseThrow(() -> notFound(id));
    }

    public Balance balance(AccountId id) {
        LockedBalance row = repository.findBalance(id).orElseThrow(() -> notFound(id));
        return toBalance(row);
    }

    /**
     * Records a balanced journal entry.
     *
     * <ol>
     *   <li>Lock the balance rows of every account involved, in ascending id order.
     *   <li>Check that each account exists and uses the entry's currency.
     *   <li>Insert the entry and its postings, then update each cached balance.
     * </ol>
     *
     * The database independently enforces balance (at commit), currency and append-only rules.
     */
    public JournalEntryId post(JournalEntryRequest request) {
        try {
            return tx.execute(status -> {
                List<AccountId> accountIds = request.postings().stream().map(PostingLine::accountId).toList();
                Map<AccountId, LockedBalance> locked = repository.lockBalances(accountIds).stream()
                        .collect(Collectors.toMap(b -> b.account().id(), Function.identity()));

                for (AccountId id : accountIds) {
                    LockedBalance balance = locked.get(id);
                    if (balance == null) {
                        throw notFound(id);
                    }
                    if (!balance.account().currency().equals(request.currency())) {
                        throw new LedgerException(Reason.CURRENCY_MISMATCH,
                                "Account %s is in %s but the entry is in %s"
                                        .formatted(id, balance.account().currency(), request.currency()));
                    }
                }

                long entryId = repository.insertJournalEntry(request);
                Map<AccountId, Long> deltas = new HashMap<>();
                for (PostingLine line : request.postings()) {
                    repository.insertPosting(entryId, line);
                    deltas.merge(line.accountId(), line.amount(), Math::addExact);
                }
                deltas.entrySet().stream()
                        .sorted(Map.Entry.comparingByKey())
                        .forEach(e -> repository.applyToBalance(e.getKey(), e.getValue()));
                return new JournalEntryId(entryId);
            });
        } catch (DataIntegrityViolationException e) {
            throw translate(e);
        }
    }

    /** Accounts whose cached balance does not equal the sum of their postings. Empty when L4 holds. */
    public List<BalanceMismatch> verifyBalances() {
        return repository.findBalanceMismatches();
    }

    private static Balance toBalance(LockedBalance row) {
        return new Balance(row.account(), Money.of(row.balance(), row.account().currency()), row.version());
    }

    private static LedgerException notFound(AccountId id) {
        return new LedgerException(Reason.ACCOUNT_NOT_FOUND, "No account with id " + id);
    }

    private static LedgerException translate(DataIntegrityViolationException e) {
        String message = String.valueOf(e.getMostSpecificCause().getMessage());
        if (message.contains("unbalanced") || message.contains("at least 2")) {
            return new LedgerException(Reason.UNBALANCED_ENTRY, message, e);
        }
        if (message.contains("does not match")) {
            return new LedgerException(Reason.CURRENCY_MISMATCH, message, e);
        }
        return new LedgerException(Reason.INTEGRITY_VIOLATION, message, e);
    }
}
