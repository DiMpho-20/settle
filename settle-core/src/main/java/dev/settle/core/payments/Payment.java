package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * A payment and its lifecycle state. Exactly one of {@code payee} (on-us) or {@code beneficiary}
 * (off-us) is set. {@code journalEntryId} is the latest entry that moved its money, and
 * {@code enquiryCount} how often the beneficiary bank has been asked about it. {@code correlationId} finds its log
 * lines; null for payments older than correlation ids.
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
        Instant createdAt,
        int enquiryCount,
        String correlationId) {

    public boolean isOffUs() {
        return beneficiary != null;
    }
}
