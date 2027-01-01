package dev.settle.core.db;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * The time of the database, which all instances share. Expiries, claims and cut-offs are written by one
 * instance and read by another, so they have to mean the same to both whatever their machines think the
 * time is.
 *
 * <p>Asking the database for every reading would cost a round trip each. This asks now and then and counts
 * on from the answer with the timer that no change of the machine's clock moves. Two instances then differ
 * by less than one round trip and what their timers drift between two questions.
 */
public class DatabaseClock extends Clock {

    private static final Logger log = LoggerFactory.getLogger(DatabaseClock.class);
    private static final Duration SLOW = Duration.ofMillis(500);
    private static final Duration WORTH_A_WARNING = Duration.ofSeconds(2);

    private record Reading(Instant time, long at) {}

    private final JdbcClient jdbc;
    private final Clock machine;
    private final LongSupplier timer;
    private volatile Reading last;
    private boolean warned;

    public DatabaseClock(JdbcClient jdbc) {
        this(jdbc, Clock.systemUTC(), System::nanoTime);
    }

    DatabaseClock(JdbcClient jdbc, Clock machine, LongSupplier timer) {
        this.jdbc = jdbc;
        this.machine = machine;
        this.timer = timer;
    }

    @Override
    public Instant instant() {
        if (last == null) {
            synchronize();
        }
        Reading reading = last;
        return reading == null ? machine.instant() : reading.time().plusNanos(timer.getAsLong() - reading.at());
    }

    /** A slow answer is less exact than counting on, so it is used only if there is no other. */
    @Scheduled(scheduler = "clockJob", fixedDelayString = "${settle.clock.poll-interval:30s}")
    public synchronized void synchronize() {
        try {
            long asked = timer.getAsLong();
            Instant time = jdbc.sql("SELECT clock_timestamp()").query((rs, row) -> rs.getTimestamp(1).toInstant()).single();
            long answered = timer.getAsLong();
            if (last != null && answered - asked > SLOW.toNanos()) {
                return;
            }
            last = new Reading(time, asked + (answered - asked) / 2);
        } catch (DataAccessException | CannotCreateTransactionException e) {
            log.warn("The database did not say what time it is, counting on from {}: {}", last == null ? "this machine's clock" : "its last answer", e.getMessage());
            return;
        }
        Duration difference = difference();
        boolean large = difference.abs().compareTo(WORTH_A_WARNING) > 0;
        if (large && !warned) {
            log.warn("This machine's clock is {} ms {} the database's. Settle goes by the database's.", difference.abs().toMillis(), difference.isNegative() ? "behind" : "ahead of");
        }
        warned = large;
    }

    /** How far this machine's clock is ahead of the database's. */
    public Duration difference() {
        return Duration.between(instant(), machine.instant());
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException("Settle keeps time in UTC");
    }
}
