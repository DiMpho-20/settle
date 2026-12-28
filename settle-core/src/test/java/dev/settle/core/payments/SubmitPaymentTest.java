package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.ledger.AccountId;
import dev.settle.core.ledger.Money;
import java.util.Currency;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The fingerprint tells a retry from a different request that reuses its key (P2). */
class SubmitPaymentTest {

    static final Currency ZAR = Currency.getInstance("ZAR");

    @Test
    void textThatLooksLikeTheNextFieldsIsStillPartOfItsOwn() {
        assertThat(toBank("A|10000|ZAR|B", 20_000, null).fingerprint())
                .isNotEqualTo(toBank("A", 10_000, "B|20000|ZAR|").fingerprint());
        assertThat(toBank("A1:B", 1, "C").fingerprint()).isNotEqualTo(toBank("A", 1, "1:BC").fingerprint());
        assertThat(toBank(null, 1, "A").fingerprint()).isNotEqualTo(toBank("A", 1, null).fingerprint());
        assertThat(toBank(null, 1, null).fingerprint()).isNotEqualTo(toBank("", 1, null).fingerprint());
    }

    @Test
    void equalRequestsHaveEqualFingerprints() {
        assertThat(toBank("A|é", 1, "x").fingerprint()).isEqualTo(toBank("A|é", 1, "x").fingerprint());
    }

    /** Short texts of separators, digits and currency codes: what it takes to imitate other fields. */
    @Test
    void differentRequestsHaveDifferentFingerprints() {
        long seed = Long.getLong("settle.seed", System.nanoTime());
        Random random = new Random(seed);
        String[] pieces = {"|", ":", "-", "1", "2", "10", "ZAR", "A", "", "é"};
        Map<String, SubmitPayment> seen = new HashMap<>();
        for (int i = 0; i < 50_000; i++) {
            SubmitPayment request = toBank(text(random, pieces), 1 + random.nextInt(12), text(random, pieces));
            SubmitPayment earlier = seen.putIfAbsent(request.fingerprint(), request);
            assertThat(earlier == null ? request : earlier).as("seed %s", seed).isEqualTo(request);
        }
    }

    private static String text(Random random, String[] pieces) {
        if (random.nextInt(8) == 0) {
            return null;
        }
        StringBuilder text = new StringBuilder();
        for (int i = random.nextInt(8); i > 0; i--) {
            text.append(pieces[random.nextInt(pieces.length)]);
        }
        return text.toString();
    }

    private static SubmitPayment toBank(String name, long amount, String reference) {
        return SubmitPayment.offUs(new AccountId(1), new Beneficiary("SIMA", "B-1", name), Money.of(amount, ZAR), reference);
    }
}
