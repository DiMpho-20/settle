package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Money;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A validated request to move money from a payer account to either a local payee account (on-us)
 * or a beneficiary at another bank (off-us).
 */
public record SubmitPayment(AccountId payer, AccountId payee, Beneficiary beneficiary, Money amount, String reference) {

    /** An on-us transfer between two accounts held in Settle. */
    public SubmitPayment(AccountId payer, AccountId payee, Money amount, String reference) {
        this(payer, payee, null, amount, reference);
    }

    /** An off-us payment to a beneficiary at another participant bank. */
    public static SubmitPayment offUs(AccountId payer, Beneficiary beneficiary, Money amount, String reference) {
        return new SubmitPayment(payer, null, beneficiary, amount, reference);
    }

    public SubmitPayment {
        Objects.requireNonNull(payer, "payer");
        Objects.requireNonNull(amount, "amount");
        if ((payee == null) == (beneficiary == null)) {
            throw new PaymentValidationException("give exactly one of a payee account or a beneficiary");
        }
        if (amount.minorUnits() <= 0) {
            throw new PaymentValidationException("amount must be positive");
        }
        if (reference != null && reference.length() > 140) {
            throw new PaymentValidationException("reference must be at most 140 characters");
        }
        if (payer.equals(payee)) {
            throw new PaymentValidationException("payer and payee must be different accounts");
        }
    }

    /**
     * SHA-256 of a canonical form of the request, used to tell an idempotent retry from a
     * different request that reuses a key. Built from parsed values, so formatting differences
     * in the JSON (whitespace, field order, "10.5" vs "10.50") do not change it.
     */
    public String fingerprint() {
        String canonical = String.join("|",
                Long.toString(payer.value()),
                payee == null ? "" : Long.toString(payee.value()),
                beneficiary == null ? "" : beneficiary.bankCode(),
                beneficiary == null ? "" : beneficiary.accountNumber(),
                beneficiary == null || beneficiary.name() == null ? "" : beneficiary.name(),
                Long.toString(amount.minorUnits()),
                amount.currency().getCurrencyCode(),
                reference == null ? "" : reference);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
