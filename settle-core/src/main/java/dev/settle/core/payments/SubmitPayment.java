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
     * in the JSON (whitespace, field order, "10.5" vs "10.50") do not change it. Each field is
     * preceded by its length, so no text can pass for the fields that follow it.
     */
    public String fingerprint() {
        StringBuilder canonical = new StringBuilder();
        for (Object field : new Object[] {
                payer.value(),
                payee == null ? null : payee.value(),
                beneficiary == null ? null : beneficiary.bankCode(),
                beneficiary == null ? null : beneficiary.accountNumber(),
                beneficiary == null ? null : beneficiary.name(),
                amount.minorUnits(),
                amount.currency().getCurrencyCode(),
                reference}) {
            if (field == null) {
                canonical.append("-;"); // absent, which is not the same as empty ("0:;")
            } else {
                String text = field.toString();
                canonical.append(text.length()).append(':').append(text).append(';');
            }
        }
        return sha256(canonical.toString());
    }

    /**
     * How fingerprints were calculated before V14, for comparison with keys stored then. Text that
     * contains the separator can make two different requests equal.
     */
    public String legacyFingerprint() {
        return sha256(String.join("|",
                Long.toString(payer.value()),
                payee == null ? "" : Long.toString(payee.value()),
                beneficiary == null ? "" : beneficiary.bankCode(),
                beneficiary == null ? "" : beneficiary.accountNumber(),
                beneficiary == null || beneficiary.name() == null ? "" : beneficiary.name(),
                Long.toString(amount.minorUnits()),
                amount.currency().getCurrencyCode(),
                reference == null ? "" : reference));
    }

    private static String sha256(String canonical) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
