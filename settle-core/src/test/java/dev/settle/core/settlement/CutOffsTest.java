package dev.settle.core.settlement;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Johannesburg is two hours ahead of UTC, so 17:00 there is 15:00Z. */
class CutOffsTest {

    private final CutOffs daily = cutOffs("17:00", "Africa/Johannesburg", null);

    @ParameterizedTest
    @CsvSource({
            "2027-03-10T14:59:59.999999Z, 2027-03-09T15:00:00Z, 2027-03-10T15:00:00Z",
            "2027-03-10T15:00:00Z,        2027-03-10T15:00:00Z, 2027-03-11T15:00:00Z",
            "2027-03-10T15:00:00.000001Z, 2027-03-10T15:00:00Z, 2027-03-11T15:00:00Z",
            // Already the 11th in Johannesburg, still the 10th in UTC.
            "2027-03-10T22:30:00Z,        2027-03-10T15:00:00Z, 2027-03-11T15:00:00Z",
            "2027-12-31T16:00:00Z,        2027-12-31T15:00:00Z, 2028-01-01T15:00:00Z"})
    void theCutOffItselfStartsTheNextCycle(Instant time, Instant previous, Instant next) {
        assertThat(daily.atOrBefore(time)).isEqualTo(previous);
        assertThat(daily.after(time)).isEqualTo(next);
    }

    @Test
    void aCycleIsNamedAfterTheDayItCloses() {
        assertThat(daily.businessDate(Instant.parse("2027-03-10T15:00:00Z"))).hasToString("2027-03-10");
    }

    @Test
    void theLocalTimeHoldsWhenClocksChange() {
        // Clocks in Berlin go forward in the night to 28 March 2027.
        CutOffs berlin = cutOffs("17:00", "Europe/Berlin", null);
        Instant saturday = Instant.parse("2027-03-27T16:00:00Z");
        Instant sunday = berlin.after(saturday);
        assertThat(sunday).isEqualTo("2027-03-28T15:00:00Z");
        assertThat(Duration.between(saturday, sunday)).isEqualTo(Duration.ofHours(23));
    }

    @Test
    void aCycleLengthReplacesTheDailyCutOff() {
        CutOffs often = cutOffs("17:00", "Africa/Johannesburg", Duration.ofSeconds(20));
        assertThat(often.atOrBefore(Instant.parse("2027-03-10T10:00:39.999Z"))).isEqualTo("2027-03-10T10:00:20Z");
        assertThat(often.after(Instant.parse("2027-03-10T10:00:40Z"))).isEqualTo("2027-03-10T10:01:00Z");
    }

    private static CutOffs cutOffs(String time, String zone, Duration length) {
        return new CutOffs(new SettlementProperties(null, null, LocalTime.parse(time), ZoneId.of(zone), length));
    }
}
