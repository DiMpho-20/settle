package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Settings that can be changed at runtime through the admin endpoint (for tests and demos). */
@Component
public class SimulatorSettings {

    private volatile String settleUrl;
    private volatile Duration reportDelay;
    private final BankProfile profile;

    private record Single(Behaviour behaviour, Instant until) {}

    /** Longer than a payment can be open, unless the operator of Settle has set unusual times. */
    private static final Duration SINGLE_LASTS = Duration.ofMinutes(15);
    private static final int MAX_SINGLES = 1000;
    private final Map<String, Single> singles = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Single> eldest) {
            return size() > MAX_SINGLES;
        }
    });

    private record Current(Behaviour behaviour, Instant until) {}

    private volatile Current current;

    public SimulatorSettings(SimulatorProperties properties) {
        this.settleUrl = properties.settleUrl();
        this.reportDelay = properties.reportDelay();
        this.profile = properties.profile();
        behave(profile.behaviour());
    }

    public String settleUrl() {
        return settleUrl;
    }

    public Duration reportDelay() {
        return reportDelay;
    }

    BankProfile profile() {
        return profile;
    }

    public Behaviour behaviour() {
        Current now = current;
        return now.until() == null || now.until().isAfter(Instant.now()) ? now.behaviour() : profile.behaviour();
    }

    /** Whether nobody has asked it to behave in another way, or that time is over. */
    boolean asUsual() {
        return behaviour().equals(profile.behaviour());
    }

    /**
     * How the bank treats this instruction: as asked for its reference, or as it treats all others. A
     * failure for one reference leaves the payments of everyone else alone.
     */
    Behaviour behaviourFor(CreditTransferInstruction instruction) {
        String reference = instruction.remittanceInformation();
        Single single = reference == null ? null : singles.get(reference);
        return single == null || single.until().isBefore(Instant.now()) ? behaviour() : single.behaviour();
    }

    void behave(String reference, Behaviour behaviour) {
        Duration lasts = behaviour.recoverAfterMillis() == null ? SINGLE_LASTS : Duration.ofMillis(behaviour.recoverAfterMillis());
        singles.put(reference, new Single(behaviour, Instant.now().plus(lasts)));
    }

    public void behave(Behaviour behaviour) {
        this.current = new Current(behaviour, behaviour.recoverAfterMillis() == null ? null : Instant.now().plusMillis(behaviour.recoverAfterMillis()));
    }

    public void update(String settleUrl, Long reportDelayMillis) {
        if (settleUrl != null) {
            this.settleUrl = settleUrl;
        }
        if (reportDelayMillis != null) {
            this.reportDelay = Duration.ofMillis(reportDelayMillis);
        }
    }
}
