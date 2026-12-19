package dev.settle.core.ledger;

import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A balanced set of postings to record atomically. Validated on construction, so an unbalanced
 * request cannot exist in memory; the database re-checks at commit (invariant L1).
 */
public record JournalEntryRequest(
        String entryType, Currency currency, String reference, String description, List<PostingLine> postings) {

    private static final Pattern ENTRY_TYPE = Pattern.compile("^[A-Z][A-Z_]*$");

    public JournalEntryRequest {
        Objects.requireNonNull(entryType, "entryType");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(postings, "postings");
        if (!ENTRY_TYPE.matcher(entryType).matches()) {
            throw new IllegalArgumentException("Entry type must be UPPER_SNAKE_CASE: " + entryType);
        }
        postings = List.copyOf(postings);
        if (postings.size() < 2) {
            throw new IllegalArgumentException("A journal entry needs at least two postings");
        }
        long sum = 0;
        for (PostingLine line : postings) {
            sum = Math.addExact(sum, line.amount());
        }
        if (sum != 0) {
            throw new IllegalArgumentException("Postings must sum to zero, but sum to " + sum);
        }
    }

    public static Builder builder(String entryType, Currency currency) {
        return new Builder(entryType, currency);
    }

    public static final class Builder {
        private final String entryType;
        private final Currency currency;
        private final List<PostingLine> postings = new ArrayList<>();
        private String reference;
        private String description;

        private Builder(String entryType, Currency currency) {
            this.entryType = entryType;
            this.currency = currency;
        }

        public Builder reference(String reference) {
            this.reference = reference;
            return this;
        }

        public Builder description(String description) {
            this.description = description;
            return this;
        }

        public Builder debit(AccountId account, long minorUnits) {
            postings.add(PostingLine.debit(account, minorUnits));
            return this;
        }

        public Builder credit(AccountId account, long minorUnits) {
            postings.add(PostingLine.credit(account, minorUnits));
            return this;
        }

        public JournalEntryRequest build() {
            return new JournalEntryRequest(entryType, currency, reference, description, postings);
        }
    }
}
