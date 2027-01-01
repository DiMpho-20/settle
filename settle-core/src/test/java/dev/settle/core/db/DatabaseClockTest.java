package dev.settle.core.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import dev.settle.core.support.IsolatedDatabase;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** A-17. Instances on machines that disagree about the time agree with each other. */
class DatabaseClockTest {

    static IsolatedDatabase database;

    @BeforeAll
    static void open() {
        database = IsolatedDatabase.create(2);
    }

    @AfterAll
    static void close() {
        database.close();
    }

    @Test
    void twoMachinesHoursApartReadTheSameTime() {
        DatabaseClock ahead = new DatabaseClock(database.jdbc(), Clock.offset(Clock.systemUTC(), Duration.ofHours(3)), System::nanoTime);
        DatabaseClock behind = new DatabaseClock(database.jdbc(), Clock.offset(Clock.systemUTC(), Duration.ofHours(-3)), System::nanoTime);

        assertThat(ahead.instant()).isCloseTo(behind.instant(), within(200, ChronoUnit.MILLIS));
        assertThat(ahead.instant()).isCloseTo(databaseTime(), within(200, ChronoUnit.MILLIS));
        assertThat(ahead.difference()).isCloseTo(Duration.ofHours(3), Duration.ofSeconds(1));
        assertThat(behind.difference()).isCloseTo(Duration.ofHours(-3), Duration.ofSeconds(1));
    }

    @Test
    void itCountsOnBetweenTwoAnswersAndIgnoresASlowOne() {
        AtomicLong timer = new AtomicLong(1_000);
        Clock machine = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        DatabaseClock clock = new DatabaseClock(database.jdbc(), machine, timer::get);
        Instant first = clock.instant();
        timer.addAndGet(Duration.ofSeconds(40).toNanos());
        assertThat(clock.instant()).isEqualTo(first.plusSeconds(40));

        // Every reading of the timer takes two seconds now, as if the answer had been that long on its way.
        DatabaseClock slow = new DatabaseClock(database.jdbc(), machine, () -> timer.addAndGet(Duration.ofSeconds(2).toNanos()));
        Instant before = slow.instant(); // the first answer is used all the same
        slow.synchronize();
        assertThat(Duration.between(before, slow.instant())).isEqualTo(Duration.ofSeconds(6));
    }

    @Test
    void withoutTheDatabaseItCountsOn() {
        IsolatedDatabase leaving = IsolatedDatabase.create(1);
        DatabaseClock clock = new DatabaseClock(leaving.jdbc());
        Instant first = clock.instant();
        leaving.close();
        clock.synchronize();
        assertThat(clock.instant()).isBetween(first, first.plusSeconds(60));

        Clock machine = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
        assertThat(new DatabaseClock(leaving.jdbc(), machine, System::nanoTime).instant()).as("nothing better is known").isEqualTo(Instant.EPOCH);
    }

    private static Instant databaseTime() {
        return JdbcClient.create(database.dataSource()).sql("SELECT clock_timestamp()").query((rs, row) -> rs.getTimestamp(1).toInstant()).single();
    }
}
