package dev.settle.core.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Currency;
import java.util.List;
import org.junit.jupiter.api.Test;

class JournalEntryRequestTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final AccountId A = new AccountId(1);
    static final AccountId B = new AccountId(2);

    @Test
    void debitsArePositiveAndCreditsNegative() {
        assertThat(PostingLine.debit(A, 100).amount()).isEqualTo(100);
        assertThat(PostingLine.credit(A, 100).amount()).isEqualTo(-100);
    }

    @Test
    void debitAndCreditRequirePositiveAmounts() {
        assertThatThrownBy(() -> PostingLine.debit(A, -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PostingLine.credit(A, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void balancedRequestIsAccepted() {
        JournalEntryRequest request = JournalEntryRequest.builder("TRANSFER", ZAR)
                .debit(A, 250)
                .credit(B, 250)
                .build();
        assertThat(request.postings()).hasSize(2);
    }

    @Test
    void unbalancedRequestCannotBeConstructed() {
        assertThatThrownBy(() -> JournalEntryRequest.builder("TRANSFER", ZAR).debit(A, 250).credit(B, 249).build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sum to zero");
    }

    @Test
    void singlePostingRequestCannotBeConstructed() {
        assertThatThrownBy(() -> new JournalEntryRequest("TRANSFER", ZAR, null, null, List.of(PostingLine.debit(A, 1))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void entryTypeMustBeUpperSnakeCase() {
        assertThatThrownBy(() -> JournalEntryRequest.builder("transfer", ZAR).debit(A, 1).credit(B, 1).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void postingsAreDefensivelyCopied() {
        var lines = new java.util.ArrayList<>(List.of(PostingLine.debit(A, 1), PostingLine.credit(B, 1)));
        JournalEntryRequest request = new JournalEntryRequest("TRANSFER", ZAR, null, null, lines);
        lines.add(PostingLine.debit(A, 5));
        assertThat(request.postings()).hasSize(2);
    }
}
