package dev.settle.messages;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * What a bank booked for payments from and to Settle during one period, in one currency (inspired by
 * camt.053). It is made from the bank's own books, which is what makes it worth comparing.
 *
 * @param statementId the same for the same bank, currency and period, however often it is asked for
 * @param servicer code of the bank whose books these are
 * @param fromDateTime start of the period, inclusive
 * @param toDateTime end of the period, exclusive
 * @param numberOfEntries how many entries follow, so that a cut-off statement is noticed
 * @param sum total of the entries' amounts, whatever their direction
 */
public record BankStatement(
        String statementId,
        Instant creationDateTime,
        String servicer,
        String currency,
        Instant fromDateTime,
        Instant toDateTime,
        int numberOfEntries,
        String sum,
        List<Entry> entries) {

    public BankStatement {
        Objects.requireNonNull(statementId, "statementId");
        Objects.requireNonNull(servicer, "servicer");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(fromDateTime, "fromDateTime");
        Objects.requireNonNull(toDateTime, "toDateTime");
        Objects.requireNonNull(sum, "sum");
        entries = List.copyOf(entries);
    }

    /**
     * One booking on the account of a customer of the bank.
     *
     * @param entryReference the bank's own reference for the booking
     * @param originalMessageId the instruction it belongs to, whichever bank sent it
     * @param originalEndToEndId the payment reference that instruction carried
     * @param creditorAccount the account that was to be paid, at whichever bank it is
     * @param creditDebitIndicator CRDT if the customer was credited, for a payment from Settle, or DBIT if it was
     *     debited, for a payment to Settle; left out means CRDT
     */
    public record Entry(
            String entryReference,
            String originalMessageId,
            String originalEndToEndId,
            String amount,
            String creditorAccount,
            Instant bookingDateTime,
            String creditDebitIndicator) {

        public static final String CREDIT = "CRDT";
        public static final String DEBIT = "DBIT";

        public Entry {
            Objects.requireNonNull(entryReference, "entryReference");
            Objects.requireNonNull(amount, "amount");
            Objects.requireNonNull(bookingDateTime, "bookingDateTime");
            creditDebitIndicator = creditDebitIndicator == null ? CREDIT : creditDebitIndicator;
        }

        /** A credit. */
        public Entry(String entryReference, String originalMessageId, String originalEndToEndId, String amount,
                     String creditorAccount, Instant bookingDateTime) {
            this(entryReference, originalMessageId, originalEndToEndId, amount, creditorAccount, bookingDateTime, CREDIT);
        }
    }
}
