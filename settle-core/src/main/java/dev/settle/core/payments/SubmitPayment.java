package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Money;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** A validated request to move money between two accounts. */
public record SubmitPayment(AccountId payer, AccountId payee, Money amount, String reference) {

    public SubmitPayment {
        Objects.requireNonNull(payer, "payer");
        Objects.requireNonNull(payee, "payee");
        Objects.requireNonNull(amount, "amount");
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
                Long.toString(payee.value()),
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
