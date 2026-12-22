package dev.settle.core.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class ResolutionPropertiesTest {

    @Test
    void enquiryDelayDoublesUpToTheMaximum() {
        var properties = properties(Duration.ofSeconds(3), Duration.ofSeconds(20));

        assertThat(IntStream.rangeClosed(1, 6).mapToObj(properties::delayAfter)).containsExactly(
                Duration.ofSeconds(3), Duration.ofSeconds(6), Duration.ofSeconds(12),
                Duration.ofSeconds(20), Duration.ofSeconds(20), Duration.ofSeconds(20));
        assertThat(properties.delayAfter(Integer.MAX_VALUE)).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void nonsenseIsRejectedAtStartUp() {
        assertThatThrownBy(() -> properties(Duration.ZERO, Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(Duration.ofSeconds(2), Duration.ofSeconds(1))).isInstanceOf(IllegalArgumentException.class);
    }

    private static ResolutionProperties properties(Duration first, Duration max) {
        return new ResolutionProperties(null, null, null, null, null, first, max, null);
    }
}
