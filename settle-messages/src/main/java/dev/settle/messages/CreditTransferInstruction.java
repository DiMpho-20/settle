package dev.settle.messages;

import java.time.Instant;
import java.util.Objects;

/** A request to credit a beneficiary at the receiving bank (inspired by pacs.008). */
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
        String remittanceInformation) {

    public CreditTransferInstruction {
        Objects.requireNonNull(messageId, "messageId");
        Objects.requireNonNull(endToEndId, "endToEndId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(creditorAccount, "creditorAccount");
        Objects.requireNonNull(creditorAgent, "creditorAgent");
    }
}
