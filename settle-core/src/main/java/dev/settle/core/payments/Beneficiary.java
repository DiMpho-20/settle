package dev.settle.core.payments;

import java.util.Objects;
import java.util.regex.Pattern;

/** A beneficiary held at another participant bank, reached through the switch. */
public record Beneficiary(String bankCode, String accountNumber, String name) {

    private static final Pattern BANK_CODE = Pattern.compile("^[A-Z0-9]{3,11}$");
    private static final Pattern ACCOUNT = Pattern.compile("^[A-Za-z0-9-]{1,34}$");

    public Beneficiary {
        Objects.requireNonNull(bankCode, "bankCode");
        Objects.requireNonNull(accountNumber, "accountNumber");
        if (!BANK_CODE.matcher(bankCode).matches()) {
            throw new PaymentValidationException("bank code must be 3-11 upper-case letters or digits");
        }
        if (!ACCOUNT.matcher(accountNumber).matches()) {
            throw new PaymentValidationException("account number must be 1-34 letters, digits or hyphens");
        }
        if (name != null && name.length() > 140) {
            throw new PaymentValidationException("beneficiary name must be at most 140 characters");
        }
    }
}
