package dev.settle.core.incoming;

import dev.settle.core.ledger.Money;
import dev.settle.messages.CreditTransferInstruction;
import java.time.Instant;
import java.util.Currency;
import java.util.Objects;
import java.util.regex.Pattern;

/** A bank's instruction in the form Settle works with. Making one checks everything that needs no database. */
record Instruction(String messageId, String endToEndId, Money amount, String creditorAccount, String creditorName, String debtorName,
                   String debtorAccount, String reference, Instant expiresAt) {

    private static final Pattern AMOUNT = Pattern.compile("^\\d{1,15}(\\.\\d{1,4})?$");
    private static final int MAX_ID = 100;
    private static final int MAX_TEXT = 140;

    static Instruction read(CreditTransferInstruction message, String sender, String ownBankCode) {
        require(sender.equals(message.debtorAgent()), "debtorAgent must be the bank that sends the instruction, " + sender);
        require(ownBankCode.equals(message.creditorAgent()), "creditorAgent must be " + ownBankCode);
        id(message.messageId(), "messageId");
        id(message.endToEndId(), "endToEndId");
        id(message.creditorAccount(), "creditorAccount");
        atMost(MAX_TEXT, message.creditorName(), "creditorName");
        atMost(MAX_TEXT, message.debtorName(), "debtorName");
        atMost(MAX_ID, message.debtorAccount(), "debtorAccount");
        atMost(MAX_TEXT, message.remittanceInformation(), "remittanceInformation");
        return new Instruction(message.messageId(), message.endToEndId(), amount(message), message.creditorAccount(),
                message.creditorName(), message.debtorName(), message.debtorAccount(), message.remittanceInformation(),
                message.expiryDateTime());
    }

    /**
     * Whether the two ask for the same. The times are left out: when the bank wrote the message changes
     * nothing, and the expiry only matters for the first one that arrives.
     */
    boolean asksForTheSameAs(Instruction other) {
        return endToEndId.equals(other.endToEndId) && amount.equals(other.amount) && creditorAccount.equals(other.creditorAccount)
                && Objects.equals(creditorName, other.creditorName) && Objects.equals(debtorName, other.debtorName)
                && Objects.equals(debtorAccount, other.debtorAccount) && Objects.equals(reference, other.reference);
    }

    boolean expiredAt(Instant now) {
        return expiresAt != null && !now.isBefore(expiresAt);
    }

    private static Money amount(CreditTransferInstruction message) {
        Currency currency;
        try {
            currency = Currency.getInstance(message.currency());
        } catch (IllegalArgumentException e) {
            throw new InvalidInstructionException("unknown currency " + message.currency());
        }
        require(AMOUNT.matcher(message.amount()).matches(), "amount must be a positive decimal string such as \"125.50\"");
        try {
            Money amount = Money.parse(message.amount(), currency);
            require(amount.minorUnits() > 0, "amount must be positive");
            return amount;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new InvalidInstructionException(e.getMessage());
        }
    }

    private static void id(String value, String field) {
        require(!value.isBlank() && value.length() <= MAX_ID, field + " must have 1 to " + MAX_ID + " characters");
    }

    private static void atMost(int length, String value, String field) {
        require(value == null || value.length() <= length, field + " must be at most " + length + " characters");
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new InvalidInstructionException(problem);
        }
    }
}
