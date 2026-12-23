package dev.settle.core.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/** Real time plus an offset that tests move forward, so deadlines pass without waiting. */
@Component
@Primary
public class MutableClock extends Clock {

    private volatile Duration offset = Duration.ZERO;
    private volatile Instant frozen;

    public void advance(Duration by) {
        offset = offset.plus(by);
    }

    /** Continues from {@code time} instead of the real time. */
    public void setTo(Instant time) {
        offset = Duration.between(Instant.now(), time);
        frozen = null;
    }

    /** Stands still at {@code time}, for tests about the exact instant. */
    public void freezeAt(Instant time) {
        frozen = time;
    }

    public void reset() {
        frozen = null;
        offset = Duration.ZERO;
    }

    @Override
    public Instant instant() {
        Instant fixed = frozen;
        return fixed != null ? fixed : Instant.now().plus(offset);
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException();
    }
}
