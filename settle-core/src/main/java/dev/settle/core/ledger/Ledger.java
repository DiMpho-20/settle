package dev.settle.core.ledger;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.LedgerException.Reason;
import dev.settle.core.ledger.LedgerRepository.LockedBalance;
import dev.settle.core.ledger.PostingResult.Posted;
import dev.settle.core.ledger.PostingResult.Rejected;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;

/**
 * The ledger's public API. Every method that writes runs in a transaction (joining the caller's
 * if one is active), so a journal entry, its postings and the balance updates commit together or
 * not at all. When the ledger owns the transaction, deadlocks and serialization failures are
 * retried by {@link TransactionRunner}.
 */
@Service
public class Ledger {

    private static final Duration ACCOUNT_WAIT = Duration.ofMillis(500);

    private static final String NUMERIC_VALUE_OUT_OF_RANGE = "22003";

    private final LedgerRepository repository;
    private final TransactionRunner tx;

    public Ledger(LedgerRepository repository, TransactionRunner tx) {
        this.repository = repository;
        this.tx = tx;
    }

    /** A ledger over an arbitrary data source, for tools and experiments outside the Spring context. */
    public static Ledger forDataSource(DataSource dataSource) {
        return new Ledger(
                new LedgerRepository(JdbcClient.create(dataSource)),
                new TransactionRunner(new DataSourceTransactionManager(dataSource)));
    }

    /** Opens an account with no floor (typical for internal accounts). */
    public Account openAccount(String code, String name, AccountType type, Currency currency) {
        return openAccount(code, name, type, currency, null);
    }

    /**
     * Opens an account. {@code holderFloor}, if given, is the lowest balance allowed from the
     * holder's point of view: zero forbids overdrafts, a negative amount is an overdraft limit.
     */
    public Account openAccount(String code, String name, AccountType type, Currency currency, Money holderFloor) {
        if (holderFloor != null && !holderFloor.currency().equals(currency)) {
            throw new IllegalArgumentException("Floor currency must match account currency");
        }
        try {
            return tx.run(status -> {
                Account account = repository.insertAccount(code, name, type, currency);
                if (holderFloor != null) {
                    repository.setHolderFloor(account.id(), holderFloor.minorUnits());
                }
                return account;
            });
        } catch (DuplicateKeyException e) {
            throw new LedgerException(Reason.DUPLICATE_ACCOUNT_CODE, "Account code already exists: " + code, e);
        }
    }

    /**
     * The account with this code, opened now if it does not exist yet. Safe when several
     * transactions need it first at the same moment: a duplicate key would abort all but one.
     */
    public Account ensureAccount(String code, String name, AccountType type, Currency currency) {
        return repository.findAccountByCode(code).orElseGet(() -> tx.run(status -> {
            repository.insertAccountIfAbsent(code, name, type, currency);
            return repository.findAccountByCode(code).orElseThrow();
        }));
    }

    public java.util.Optional<Account> accountByCode(String code) {
        return repository.findAccountByCode(code);
    }

    public Account account(AccountId id) {
        return repository.findAccount(id).orElseThrow(() -> notFound(id).toException());
    }

    public Balance balance(AccountId id) {
        return toBalance(repository.findBalance(id).orElseThrow(() -> notFound(id).toException()));
    }

    /**
     * Waits, inside a transaction, until the account's balance row is free. Call it before posting an
     * entry that also needs a row many others need, so that the wait does not hold that one. It gives
     * up sooner than other waits for a lock: whoever waits here also keeps a place in the queue for
     * the shared row, and few can wait for the same account, so its owner has had time to finish.
     */
    public void awaitUnlocked(AccountId id) {
        repository.awaitUnlocked(id, ACCOUNT_WAIT);
    }

    /**
     * The account's balance, which no other transaction can change until the caller's ends. Without a
     * transaction of the caller's own it is only the balance of this moment.
     */
    public Balance lockBalance(AccountId id) {
        return tx.run(status -> repository.lockBalances(List.of(id)).stream().findFirst().map(Ledger::toBalance)
                .orElseThrow(() -> notFound(id).toException()));
    }

    /** Closes an empty account for good. Entries that touch it are rejected from then on. */
    public void closeAccount(AccountId id) {
        tx.run(status -> {
            if (lockBalance(id).ledgerAmount().minorUnits() != 0) {
                throw new IllegalStateException("account " + id + " still has a balance");
            }
            repository.close(id);
            return null;
        });
    }

    /** Records a balanced journal entry, throwing {@link LedgerException} if it is rejected. */
    public JournalEntryId post(JournalEntryRequest request) {
        return switch (tryPost(request)) {
            case Posted posted -> posted.entryId();
            case Rejected rejected -> throw rejected.toException();
        };
    }

    /**
     * Records a balanced journal entry, or explains why not without writing anything.
     *
     * <ol>
     *   <li>Lock the balance rows of every account involved, in ascending id order, so two
     *       transactions touching the same accounts always queue instead of deadlocking.
     *   <li>Check each account exists, is not closed, uses the entry's currency and stays within its floor (L6).
     *   <li>Insert the entry and its postings, then update each cached balance.
     * </ol>
     *
     * The database independently enforces balance (at commit), currency, floors and append-only.
     */
    public PostingResult tryPost(JournalEntryRequest request) {
        try {
            return tx.run(status -> {
                Map<AccountId, Long> deltas = new TreeMap<>();
                for (PostingLine line : request.postings()) {
                    deltas.merge(line.accountId(), line.amount(), Math::addExact);
                }
                Map<AccountId, LockedBalance> locked = repository.lockBalances(deltas.keySet()).stream()
                        .collect(Collectors.toMap(b -> b.account().id(), Function.identity()));

                for (Map.Entry<AccountId, Long> delta : deltas.entrySet()) {
                    LockedBalance balance = locked.get(delta.getKey());
                    if (balance == null) {
                        return notFound(delta.getKey());
                    }
                    if (balance.closed()) {
                        return new Rejected(Reason.ACCOUNT_CLOSED, "Account %s is closed".formatted(delta.getKey()));
                    }
                    if (!balance.account().currency().equals(request.currency())) {
                        return new Rejected(Reason.CURRENCY_MISMATCH, "Account %s is in %s but the entry is in %s"
                                .formatted(delta.getKey(), balance.account().currency(), request.currency()));
                    }
                    if (!balance.allows(delta.getValue())) {
                        return new Rejected(Reason.INSUFFICIENT_FUNDS,
                                "Account %s would go below its floor".formatted(delta.getKey()));
                    }
                }

                long entryId = repository.insertJournalEntry(request);
                for (PostingLine line : request.postings()) {
                    repository.insertPosting(entryId, line);
                }
                deltas.forEach(repository::applyToBalance);
                return new Posted(new JournalEntryId(entryId));
            });
        } catch (DataIntegrityViolationException e) {
            throw translate(e);
        } catch (ArithmeticException e) {
            throw new LedgerException(Reason.AMOUNT_OUT_OF_RANGE, "A balance would exceed what the ledger can hold", e);
        }
    }

    /** Accounts whose cached balance does not equal the sum of their postings. Empty when L4 holds. */
    public List<BalanceMismatch> verifyBalances() {
        return repository.findBalanceMismatches();
    }

    private static Balance toBalance(LockedBalance row) {
        Currency currency = row.account().currency();
        Money floor = row.holderFloor() == null ? null : Money.of(row.holderFloor(), currency);
        return new Balance(row.account(), Money.of(row.balance(), currency), row.version(), floor);
    }

    private static Rejected notFound(AccountId id) {
        return new Rejected(Reason.ACCOUNT_NOT_FOUND, "No account with id " + id);
    }

    private static LedgerException translate(DataIntegrityViolationException e) {
        String message = String.valueOf(e.getMostSpecificCause().getMessage());
        if (e.getMostSpecificCause() instanceof SQLException sql && NUMERIC_VALUE_OUT_OF_RANGE.equals(sql.getSQLState())) {
            return new LedgerException(Reason.AMOUNT_OUT_OF_RANGE, message, e);
        }
        if (message.contains("unbalanced") || message.contains("at least 2")) {
            return new LedgerException(Reason.UNBALANCED_ENTRY, message, e);
        }
        if (message.contains("does not match")) {
            return new LedgerException(Reason.CURRENCY_MISMATCH, message, e);
        }
        if (e instanceof DuplicateKeyException) {
            return new LedgerException(Reason.DUPLICATE_ENTRY, message, e);
        }
        if (message.contains("account_balance_within_floor")) {
            return new LedgerException(Reason.INSUFFICIENT_FUNDS, message, e);
        }
        return new LedgerException(Reason.INTEGRITY_VIOLATION, message, e);
    }
}
