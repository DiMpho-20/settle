package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * A payment and its lifecycle state. Exactly one of {@code payee} (on-us) or {@code beneficiary}
 * (off-us) is set. {@code journalEntryId} is the entry that first moved the payer's money.
 */
public record Payment(
        UUID id,
        PaymentState state,
        AccountId payer,
        AccountId payee,
        Beneficiary beneficiary,
        Money amount,
        String reference,
        String rejectionReason,
        JournalEntryId journalEntryId,
        Instant createdAt) {

    public boolean isOffUs() {
        return beneficiary != null;
    }
}
