package dev.settle.core.security;

import dev.settle.core.customers.SignUpSettings;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** How often one network address can sign somebody up. Kept in memory, like the {@link LoginThrottle}. */
@Component
public class SignUpLimit {

    private static final Duration WINDOW = Duration.ofHours(1);

    private final int most;
    private final Clock clock;
    private final Map<String, Deque<Instant>> byAddress = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Deque<Instant>> eldest) {
            return size() > LoginThrottle.MAX_ADDRESSES;
        }
    };

    SignUpLimit(SignUpSettings settings, Clock clock) {
        this.most = settings.perHourAndAddress();
        this.clock = clock;
    }

    /** Counts a sign-up and returns zero, or returns how long this address has to wait for its next one. */
    public synchronized Duration take(String address) {
        Instant now = clock.instant();
        Deque<Instant> before = byAddress.computeIfAbsent(LoginThrottle.network(address), network -> new ArrayDeque<>());
        while (!before.isEmpty() && !before.peekFirst().plus(WINDOW).isAfter(now)) {
            before.removeFirst();
        }
        if (before.size() >= most) {
            return before.isEmpty() ? WINDOW : Duration.between(now, before.peekFirst().plus(WINDOW));
        }
        before.addLast(now);
        return Duration.ZERO;
    }
}
