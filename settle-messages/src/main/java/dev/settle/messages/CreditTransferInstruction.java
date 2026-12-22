package dev.settle.messages;

import java.time.Instant;
import java.util.Objects;

/**
 * A request to credit a beneficiary at the receiving bank (inspired by pacs.008).
 *
 * @param expiryDateTime the receiving bank must reject this instruction if it first arrives at or
 *     after this instant. That promise is what lets the sender act on "never received" once the
 *     instant has passed. A Settle rule, not a pacs.008 element; null means no expiry.
 */
public record CreditTransferInstruction(
        String messageId,
        Instant creationDateTime,
        String endToEndId,
        String amount,
        String currency,
        String debtorName,
        String debtorAccount,
        String debtorAgent,
        String creditorName,
        String creditorAccount,
        String creditorAgent,
        String remittanceInformation,
        Instant expiryDateTime) {

    public CreditTransferInstruction {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(endToEndId, "endToEndId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(creditorAccount, "creditorAccount");
        Objects.requireNonNull(creditorAgent, "creditorAgent");
    }

    public boolean expiredAt(Instant now) {
        return expiryDateTime != null && !now.isBefore(expiryDateTime);
    }
}
