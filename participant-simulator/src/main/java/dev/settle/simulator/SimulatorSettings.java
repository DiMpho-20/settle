package dev.settle.simulator;

import java.time.Duration;
import org.springframework.stereotype.Component;

/** Settings that can be changed at runtime through the admin endpoint (for tests and demos). */
@Component
public class SimulatorSettings {

    private volatile String settleUrl;
    private volatile Duration reportDelay;
    private volatile Behaviour behaviour = Behaviour.WELL_BEHAVED;

    public SimulatorSettings(SimulatorProperties properties) {
        this.settleUrl = properties.settleUrl();
        this.reportDelay = properties.reportDelay();
    }

    public String settleUrl() {
        return settleUrl;
    }

    public Duration reportDelay() {
        return reportDelay;
    }

    public Behaviour behaviour() {
        return behaviour;
    }

    public void behave(Behaviour behaviour) {
        this.behaviour = behaviour;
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
