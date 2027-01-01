package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LoginThrottleTest {

    static final String HOME = "192.0.2.1";

    Instant now = Instant.parse("2027-01-01T10:00:00Z");
    final LoginThrottle throttle = new LoginThrottle(new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    });

    @Test
    void thePauseDoublesWithEachFailureUpToAMinute() {
        fail(HOME, LoginThrottle.FREE_ATTEMPTS - 1);
        assertThat(throttle.pauseFor(HOME)).isZero();

        for (int seconds : List.of(1, 2, 4, 8, 16, 32, 60, 60)) {
            fail(HOME, 1);
            assertThat(throttle.pauseFor(HOME)).isEqualTo(Duration.ofSeconds(seconds));
            now = now.plusSeconds(seconds);
            assertThat(throttle.pauseFor(HOME)).as("over").isZero();
        }
    }

    /** Requests that were let in together all count, so that sending many at once gains nothing. */
    @Test
    void manyFailuresAtOnceLeadStraightToTheLongestPause() {
        fail(HOME, 200);
        assertThat(throttle.pauseFor(HOME)).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void aGuesserDoesNotLockOutAnyoneElse() {
        fail(HOME, 50);
        assertThat(throttle.pauseFor("192.0.2.2")).isZero();
        assertThat(throttle.pauseFor(null)).isZero();
    }

    /** One IPv6 customer has at least 2^64 addresses to choose from. */
    @Test
    void ipv6AddressesOfOneNetworkCountTogether() {
        fail("2001:db8:1:2::1", 50);
        assertThat(throttle.pauseFor("2001:db8:1:2:ffff:ffff:ffff:ffff")).isPositive();
        assertThat(throttle.pauseFor("2001:db8:1:3::1")).isZero();
    }

    @Test
    void successAndTimeBothClearTheCount() {
        fail(HOME, 50);
        throttle.succeeded(HOME);
        assertThat(throttle.pauseFor(HOME)).isZero();

        fail(HOME, LoginThrottle.FREE_ATTEMPTS - 1);
        now = now.plus(Duration.ofMinutes(16));
        fail(HOME, 1);
        assertThat(throttle.pauseFor(HOME)).as("old failures are forgotten").isZero();
    }

    @Test
    void memoryIsBounded() {
        for (int i = 0; i < LoginThrottle.MAX_ADDRESSES + 100; i++) {
            fail("10." + (i >> 16) + "." + (i >> 8 & 255) + "." + (i & 255), 1);
        }
        assertThat(throttle.size()).isEqualTo(LoginThrottle.MAX_ADDRESSES);
    }

    /** All of them look at the throttle before any password has been checked, as a real flood does. */
    @Test
    void guessesSentTogetherGetNoMoreAttemptsThanGuessesSentOneByOne() throws Exception {
        var lookedAt = new AtomicInteger();
        var ready = new CountDownLatch(100);
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 100; i++) {
                clients.submit(() -> {
                    ready.countDown();
                    ready.await();
                    if (throttle.begin(HOME).isZero()) {
                        lookedAt.incrementAndGet();
                        Thread.sleep(50); // the password is compared
                        throttle.failed(HOME);
                        throttle.ended(HOME);
                    }
                    return null;
                });
            }
        }
        assertThat(lookedAt).hasValue(LoginThrottle.FREE_ATTEMPTS);
        now = now.plusSeconds(1);
        assertThat(throttle.begin(HOME)).as("one more after the pause").isZero();
    }

    @Test
    void requestsWithTheRightPasswordWaitForEachOtherInsteadOfFailing() throws Exception {
        var refused = new AtomicInteger();
        try (var clients = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 40; i++) {
                clients.submit(() -> {
                    if (throttle.begin(HOME).isZero()) {
                        Thread.sleep(5);
                        throttle.succeeded(HOME);
                        throttle.ended(HOME);
                    } else {
                        refused.incrementAndGet();
                    }
                    return null;
                });
            }
        }
        assertThat(refused).hasValue(0);
        assertThat(throttle.size()).as("nothing is remembered").isZero();
    }

    private void fail(String address, int times) {
        for (int i = 0; i < times; i++) {
            throttle.failed(address);
        }
    }
}
