package dev.settle.core.security;

import static dev.settle.core.security.RequestLimiter.Kind.CHANGE;
import static dev.settle.core.security.RequestLimiter.Kind.CHECK;
import static dev.settle.core.security.RequestLimiter.Kind.READ;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.security.RequestLimiter.Kind;
import dev.settle.core.security.RequestLimits.Rate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class RequestLimiterTest {

    final AtomicLong now = new AtomicLong();

    private RequestLimiter limiter(int atOnce, int checksAtOnce) {
        return new RequestLimiter(new RequestLimits(true, new Rate(10, 60), new Rate(3, 6), new Rate(2, 6), atOnce, checksAtOnce), now::get);
    }

    private static boolean ask(RequestLimiter limiter, String address, Kind kind) {
        try (var admission = limiter.admit(address, kind)) {
            return admission.granted();
        }
    }

    @Test
    void anAddressHasAStoreThatFillsUpAgain() {
        RequestLimiter limiter = limiter(8, 2);
        for (int i = 0; i < 10; i++) {
            assertThat(ask(limiter, "198.51.100.1", READ)).isTrue();
        }
        assertThat(limiter.admit("198.51.100.1", READ).retryAfter()).isEqualTo(Duration.ofSeconds(1));
        assertThat(ask(limiter, "198.51.100.2", READ)).as("another visitor").isTrue();

        now.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(ask(limiter, "198.51.100.1", READ)).isTrue();
        assertThat(ask(limiter, "198.51.100.1", READ)).isTrue();
        assertThat(ask(limiter, "198.51.100.1", READ)).isFalse();

        now.addAndGet(Duration.ofDays(1).toNanos());
        assertThat(IntStream.range(0, 20).filter(i -> ask(limiter, "198.51.100.1", READ)).count()).as("never more than the store holds").isEqualTo(10);
    }

    @Test
    void changesAndChecksHaveSmallerStoresAndReadingGoesOn() {
        RequestLimiter limiter = limiter(8, 2);
        assertThat(IntStream.range(0, 5).filter(i -> ask(limiter, "198.51.100.1", CHANGE)).count()).isEqualTo(3);
        assertThat(IntStream.range(0, 5).filter(i -> ask(limiter, "198.51.100.1", CHECK)).count()).isEqualTo(2);
        assertThat(ask(limiter, "198.51.100.1", READ)).isTrue();
    }

    @Test
    void oneCustomerOfAProviderCannotCountAsMany() {
        RequestLimiter limiter = limiter(8, 2);
        assertThat(IntStream.range(0, 30).filter(i -> ask(limiter, "2001:db8:1:2::" + Integer.toHexString(i + 1), READ)).count()).isEqualTo(10);
    }

    /** Requests sent at the same moment are counted one by one. */
    @Test
    void manyRequestsAtOnceGetNoMoreThanTheStoreHolds() throws Exception {
        RequestLimiter limiter = limiter(8, 2);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Boolean>> work = IntStream.range(0, 200).<Callable<Boolean>>mapToObj(i -> () -> ask(limiter, "198.51.100.1", READ)).toList();
            long granted = 0;
            for (Future<Boolean> answer : pool.invokeAll(work)) {
                granted += answer.get() ? 1 : 0;
            }
            assertThat(granted).isEqualTo(10);
        }
    }

    @Test
    void oneAddressCannotHoldMoreThanItsPlacesAndOthersGoOn() throws Exception {
        RequestLimiter limiter = limiter(2, 2);
        var first = limiter.admit("198.51.100.1", READ);
        var second = limiter.admit("198.51.100.1", READ);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> third = pool.submit(() -> ask(limiter, "198.51.100.1", READ));
            Thread.sleep(200);
            assertThat(third.isDone()).as("it waits").isFalse();
            assertThat(ask(limiter, "198.51.100.2", READ)).isTrue();
            first.close();
            assertThat(third.get()).isTrue();
        }
        second.close();
    }

    @Test
    void checksOfAllAddressesShareTheirPlaces() throws Exception {
        RequestLimiter limiter = limiter(8, 1);
        var running = limiter.admit("198.51.100.1", CHECK);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> other = pool.submit(() -> ask(limiter, "198.51.100.2", CHECK));
            Thread.sleep(200);
            assertThat(other.isDone()).isFalse();
            running.close();
            assertThat(other.get()).isTrue();
        }
    }

    @Test
    void itRemembersALimitedNumberOfAddresses() {
        RequestLimiter limiter = limiter(8, 2);
        for (int i = 0; i < RequestLimiter.MAX_ADDRESSES + 100; i++) {
            ask(limiter, "10.%d.%d.%d".formatted(i >> 16, i >> 8 & 255, i & 255), READ);
        }
        assertThat(limiter.size()).isEqualTo(RequestLimiter.MAX_ADDRESSES);
    }

    @Test
    void settingsWithoutRoomAreRefused() {
        assertThatThrownBy(() -> new RequestLimits(true, new Rate(0, 5), new Rate(1, 1), new Rate(1, 1), 1, 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RequestLimits(true, new Rate(1, 1), new Rate(1, 1), new Rate(1, 1), 0, 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
