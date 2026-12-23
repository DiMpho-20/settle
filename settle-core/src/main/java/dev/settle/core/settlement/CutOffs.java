package dev.settle.core.settlement;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import org.springframework.stereotype.Component;

/** The sequence of cut-off times: one a day, or one every {@code cycleLength}. */
@Component
class CutOffs {

    private final SettlementProperties properties;

    CutOffs(SettlementProperties properties) {
        this.properties = properties;
    }

    /** The first cut-off strictly after {@code time}: at the cut-off itself, the next one applies. */
    Instant after(Instant time) {
        if (properties.cycleLength() != null) {
            return floor(time).plus(properties.cycleLength());
        }
        LocalDate day = businessDate(time);
        Instant cutOff = on(day);
        return cutOff.isAfter(time) ? cutOff : on(day.plusDays(1));
    }

    /** The last cut-off at or before {@code time}. */
    Instant atOrBefore(Instant time) {
        if (properties.cycleLength() != null) {
            return floor(time);
        }
        LocalDate day = businessDate(time);
        Instant cutOff = on(day);
        return cutOff.isAfter(time) ? on(day.minusDays(1)) : cutOff;
    }

    /** The local date of a cut-off, which names its cycle. */
    LocalDate businessDate(Instant cutOff) {
        return LocalDate.ofInstant(cutOff, properties.zone());
    }

    private Instant on(LocalDate day) {
        return ZonedDateTime.of(day, properties.cutOff(), properties.zone()).toInstant();
    }

    private Instant floor(Instant time) {
        long length = properties.cycleLength().toMillis();
        return Instant.ofEpochMilli(Math.floorDiv(time.toEpochMilli(), length) * length);
    }
}
