package dev.settle.core.customers;

import dev.settle.core.db.TransactionRunner;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.PaymentService;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Currency;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Signs customers up, finds them and forgets them. See ADR-0031. */
@Service
public class Customers {

    public static final Currency CURRENCY = Currency.getInstance("ZAR");
    static final Money OPENING_BALANCE = Money.of(1000_00, CURRENCY);
    static final String SIGN_UP_ENTRY_TYPE = "SIGN_UP_CREDIT";
    static final String CLOSING_ENTRY_TYPE = "ACCOUNT_CLOSED";

    private static final Logger log = LoggerFactory.getLogger(Customers.class);

    /** What a login is checked against. */
    public record Credentials(UUID id, String passwordHash) {}

    private final JdbcClient jdbc;
    private final TransactionRunner tx;
    private final Ledger ledger;
    private final PaymentService payments;
    private final PasswordEncoder passwords;
    private final Clock clock;

    Customers(JdbcClient jdbc, TransactionRunner tx, Ledger ledger, PaymentService payments, PasswordEncoder passwords, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.ledger = ledger;
        this.payments = payments;
        this.passwords = passwords;
        this.clock = clock;
    }

    /**
     * Stores the customer, opens the account and pays in the pretend money: all of it or nothing. If the
     * email is known already, nothing happens. The caller is not told, and must not tell.
     */
    public void signUp(SignUp form) {
        // Slow on purpose. It comes before the transaction, which would hold a connection meanwhile, and it is
        // done for a known email too, so that the time of the answer does not give it away.
        String hash = passwords.encode(form.password());
        String code = PaymentService.CUSTOMER_ACCOUNT_PREFIX + UUID.randomUUID().toString().replace("-", "").substring(0, 10).toUpperCase();
        boolean opened = tx.run(status -> {
            // Waits for another sign-up with the same email and then finds it there.
            int added = jdbc.sql("""
                            INSERT INTO customer (id, first_name, email, password_hash, account_code)
                            VALUES (?, ?, ?, ?, ?) ON CONFLICT (lower(email)) DO NOTHING
                            """)
                    .params(UUID.randomUUID(), form.firstName(), form.email(), hash, code).update();
            if (added == 0) {
                return false;
            }
            Account account = ledger.openAccount(code, code, AccountType.LIABILITY, CURRENCY, Money.of(0, CURRENCY));
            ledger.post(JournalEntryRequest.builder(SIGN_UP_ENTRY_TYPE, CURRENCY)
                    .reference(reference(code)).description("Pretend money for a new customer")
                    .debit(funding(), OPENING_BALANCE.minorUnits())
                    .credit(account.id(), OPENING_BALANCE.minorUnits())
                    .build());
            return true;
        });
        if (opened) {
            log.info("A customer signed up and has account {}", code);
        }
    }

    public Optional<Credentials> credentials(String email) {
        String address = email == null ? "" : email.strip();
        if (!SignUp.isEmail(address)) {
            return Optional.empty();
        }
        return jdbc.sql("SELECT id, password_hash FROM customer WHERE lower(email) = lower(?)").param(address)
                .query((rs, row) -> new Credentials(rs.getObject("id", UUID.class), rs.getString("password_hash"))).optional();
    }

    public Optional<Customer> find(UUID id) {
        record Row(String firstName, String email, Instant since, String account) {}
        return jdbc.sql("SELECT first_name, email, created_at, account_code FROM customer WHERE id = ?").param(id)
                .query((rs, row) -> new Row(rs.getString("first_name"), rs.getString("email"), rs.getTimestamp("created_at").toInstant(),
                        rs.getString("account_code"))).optional()
                .map(row -> new Customer(id, row.firstName(), row.email(), row.since(), ledger.accountByCode(row.account()).orElseThrow()));
    }

    public boolean hasPassword(UUID id, String password) {
        return jdbc.sql("SELECT password_hash FROM customer WHERE id = ?").param(id).query(String.class).optional()
                .filter(hash -> passwords.matches(password == null ? "" : password, hash)).isPresent();
    }

    /**
     * Gives the customer a new password and ends their sessions everywhere else, so that somebody who knew
     * the old one is out. The caller has checked the old one.
     *
     * @param session the one that stays
     */
    public void changePassword(Customer customer, String password, String session) {
        SignUp.checkPassword(password, customer.email());
        String hash = passwords.encode(password); // slow on purpose, and therefore before the transaction
        tx.run(status -> {
            jdbc.sql("UPDATE customer SET password_hash = ? WHERE id = ?").params(hash, customer.id()).update();
            jdbc.sql("DELETE FROM spring_session WHERE principal_name = ? AND session_id <> ?").params(customer.id().toString(), session).update();
            return null;
        });
        log.info("The customer with account {} has a new password", customer.account().code());
    }

    /**
     * Keeps what a customer wrote beside their own payment. In the payment's transaction, so that there is
     * never one without the other.
     */
    public void note(Customer customer, UUID payment, String note) {
        jdbc.sql("INSERT INTO customer_payment_note (payment_id, customer_id, note) VALUES (?, ?, ?)")
                .params(payment, customer.id(), note).update();
    }

    /**
     * Forgets the customer: takes the rest of the pretend money back, closes the account, and deletes the
     * name, the email, the notes and every session. The ledger keeps its entries, which name only the account.
     *
     * @throws MoneyOnItsWayException while a payment could still come back to the account
     */
    public void delete(Customer customer) {
        AccountId account = customer.account().id();
        tx.run(status -> {
            if (jdbc.sql("DELETE FROM customer WHERE id = ?").param(customer.id()).update() == 0) {
                return null; // another request was quicker
            }
            // From here on no payment can start. One that started before is visible now.
            Money rest = ledger.lockBalance(account).holderAmount();
            if (payments.hasMoneyInTransit(account)) {
                throw new MoneyOnItsWayException();
            }
            if (rest.minorUnits() > 0) {
                ledger.post(JournalEntryRequest.builder(CLOSING_ENTRY_TYPE, CURRENCY)
                        .reference(reference(customer.account().code())).description("Rest of the pretend money")
                        .debit(account, rest.minorUnits())
                        .credit(funding(), rest.minorUnits())
                        .build());
            }
            ledger.closeAccount(account);
            jdbc.sql("DELETE FROM spring_session WHERE principal_name = ?").param(customer.id().toString()).update();
            return null;
        });
        log.info("A customer deleted their details; account {} is closed", customer.account().code());
    }

    /** Sign-ups in the last 24 hours, with those whose details are deleted again. */
    public long signUpsToday() {
        return jdbc.sql("SELECT count(*) FROM journal_entry WHERE entry_type = '" + SIGN_UP_ENTRY_TYPE + "' AND created_at > ?")
                .param(Timestamp.from(clock.instant().minus(Duration.ofDays(1)))).query(Long.class).single();
    }

    public static String reference(String accountCode) {
        return "customer-account:" + accountCode;
    }

    /** The account that all pretend money comes from. */
    private AccountId funding() {
        return ledger.ensureAccount("SIM-FUNDING-" + CURRENCY, "Simulation funding " + CURRENCY, AccountType.EQUITY, CURRENCY).id();
    }
}
