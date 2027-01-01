package dev.settle.core.api;

import dev.settle.core.console.AccountBook;
import dev.settle.core.console.Page;
import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Balance;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.security.GuestAccounts;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Accounts, as their holders see them. A guest sees only the accounts of their own session, and is told
 * of all others that they do not exist.
 */
@RestController
@RequestMapping("/accounts")
class AccountController {

    record AccountResponse(long id, String code, String name, String type, String currency, String balance,
                           String floor, long version) {

        static AccountResponse from(Balance balance) {
            var account = balance.account();
            return new AccountResponse(account.id().value(), account.code(), account.name(), account.type().name(),
                    account.currency().getCurrencyCode(), balance.holderAmount().toMajorUnits().toPlainString(),
                    balance.holderFloor() == null ? null : balance.holderFloor().toMajorUnits().toPlainString(),
                    balance.version());
        }
    }

    /** @param next pass it back as {@code cursor}; null on the last page */
    record Statement(AccountResponse account, List<AccountBook.Line> lines, String next) {}

    private final Ledger ledger;
    private final AccountBook book;
    private final GuestAccounts guests;

    AccountController(Ledger ledger, AccountBook book, GuestAccounts guests) {
        this.ledger = ledger;
        this.book = book;
        this.guests = guests;
    }

    /** Customers' accounts, the newest first. {@code search} is the beginning of a name or an account code. */
    @GetMapping
    Page<AccountBook.Customer> customers(@RequestParam(required = false) String search, @RequestParam(required = false) String cursor,
                                         @RequestParam(defaultValue = "25") int limit, HttpServletRequest request) {
        return book.customers(search, guests.limitedTo(request), cursor, Requests.pageSize(limit));
    }

    @GetMapping("/{id}")
    AccountResponse get(@PathVariable long id, HttpServletRequest request) {
        return account(id, request);
    }

    /** What moved on a customer's account, the newest first, with the balance after each movement. */
    @GetMapping("/{id}/statement")
    Statement statement(@PathVariable long id, @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                        @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "25") int limit, HttpServletRequest request) {
        Requests.period(from, to);
        AccountResponse account = account(id, request);
        if (!account.code().startsWith(PaymentService.CUSTOMER_ACCOUNT_PREFIX)) {
            throw new NotFoundException("No customer account " + id);
        }
        Page<AccountBook.Line> lines = book.statement(id, from, to, cursor, Requests.pageSize(limit));
        return new Statement(account, lines.items(), lines.next());
    }

    private AccountResponse account(long id, HttpServletRequest request) {
        if (!guests.mayUse(request, id)) {
            throw new NotFoundException("No account " + id);
        }
        try {
            return AccountResponse.from(ledger.balance(new AccountId(id)));
        } catch (LedgerException e) {
            throw new NotFoundException("No account " + id);
        }
    }
}
