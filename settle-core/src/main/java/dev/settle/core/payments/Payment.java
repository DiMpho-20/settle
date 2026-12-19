package dev.settle.core.payments;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.JournalEntryId;
import dev.settle.core.ledger.Money;
import java.time.Instant;
import java.util.UUID;

public record Payment(
        UUID id,
        PaymentState state,
        AccountId payer,
        AccountId payee,
        Money amount,
        String reference,
        String rejectionReason,
        JournalEntryId journalEntryId,
        Instant createdAt) {}
