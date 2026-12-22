package dev.settle.simulator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Kills the bank. By default the whole process halts at once, with no shutdown hooks and no
 * chance to answer open requests, like {@code kill -9}. Tests that run the bank inside their own
 * JVM replace the action.
 */
@Component
public class CrashSwitch {

    private static final Logger log = LoggerFactory.getLogger(CrashSwitch.class);

    private volatile Runnable action = () -> Runtime.getRuntime().halt(137);

    public void replaceAction(Runnable action) {
        this.action = action;
    }

    void crash(String when) {
        log.error("Simulated crash {}", when);
        action.run();
    }
}
