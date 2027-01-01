package dev.settle.core.api;

import dev.settle.core.console.Page;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.OperatorAction.Justification;
import java.security.Principal;
import java.time.Instant;
import java.util.Currency;
import java.util.regex.Pattern;

/** Parsing helpers shared by controllers. Every failure becomes a 400. */
final class Requests {

    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[\\x21-\\x7E]{1,255}$");
    private static final Pattern AMOUNT = Pattern.compile("^\\d{1,15}(\\.\\d{1,4})?$");

    private static final Instant EARLIEST = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("9999-01-01T00:00:00Z");

    private Requests() {}

    static String idempotencyKey(String key) {
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new BadRequestException("Idempotency-Key must be 1-255 printable ASCII characters");
        }
        return key;
    }

    static Currency currency(String code) {
        if (code == null) {
            throw new BadRequestException("currency is required");
        }
        try {
            Currency currency = Currency.getInstance(code);
            if (currency.getDefaultFractionDigits() < 0) {
                throw new BadRequestException("currency " + code + " is not money that can be paid with");
            }
            return currency;
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("unknown currency " + code);
        }
    }

    static Money amount(String amount, Currency currency) {
        if (amount == null || !AMOUNT.matcher(amount).matches()) {
            throw new BadRequestException("amount must be a string such as \"125.50\": digits without a sign, with at most 4 decimals");
        }
        try {
            return Money.parse(amount, currency);
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new BadRequestException(e.getMessage());
        }
    }

    /**
     * Who is acting and why. With a login the name is the login's, because a name that the caller
     * types proves nothing; without one it is all there is.
     */
    static Justification justification(Principal login, String typedName, String reason) {
        if (login == null) {
            return new Justification(typedName, reason);
        }
        if (typedName != null && !typedName.isBlank() && !typedName.trim().equals(login.getName())) {
            throw new BadRequestException("operator is taken from the login, which is " + login.getName() + "; leave it out");
        }
        return new Justification(login.getName(), reason);
    }

    static int pageSize(int limit) {
        if (limit < 1 || limit > Page.MAX_SIZE) {
            throw new BadRequestException("limit must be between 1 and " + Page.MAX_SIZE);
        }
        return limit;
    }

    /** Both are optional. The database keeps times from 4713 BC on, which a typing error can go beyond. */
    static void period(Instant from, Instant to) {
        for (Instant time : new Instant[] {from, to}) {
            if (time != null && (time.isBefore(EARLIEST) || time.isAfter(LATEST))) {
                throw new BadRequestException("from and to must be between " + EARLIEST + " and " + LATEST);
            }
        }
        if (from != null && to != null && !from.isBefore(to)) {
            throw new BadRequestException("from must be before to");
        }
    }

    static long required(Long value, String field) {
        if (value == null) {
            throw new BadRequestException(field + " is required");
        }
        return value;
    }
}
