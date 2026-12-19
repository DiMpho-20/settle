package dev.settle.core.ledger;

/**
 * Outcome of {@link Ledger#tryPost}. Business rejections are returned as values rather than
 * thrown, so a caller running inside its own transaction (for example, recording a rejected
 * payment) is not forced to roll back.
 */
public sealed interface PostingResult {

    record Posted(JournalEntryId entryId) implements PostingResult {}

    record Rejected(LedgerException.Reason reason, String message) implements PostingResult {

        public LedgerException toException() {
            return new LedgerException(reason, message);
        }
    }
}
