package dev.settle.core.chaos;

import dev.settle.core.SettleApplication;
import dev.settle.core.faults.FaultPoints;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Primary;

/** Settle as shipped, except that it can halt the process when it reaches a chosen step. */
final class CrashingSettle {

    static final int EXIT_CODE = 99;

    /** Halts at the nth arrival at {@code chaos.crash-at}; does nothing if that is not set. */
    @Primary
    static class HaltingFaultPoints extends FaultPoints {

        private final String crashAt;
        private final AtomicInteger remaining;

        HaltingFaultPoints(@Value("${chaos.crash-at:}") String crashAt, @Value("${chaos.crash-after:1}") int after) {
            this.crashAt = crashAt;
            this.remaining = new AtomicInteger(after);
        }

        @Override
        public void reach(Point point) {
            if (point.name().equals(crashAt) && remaining.decrementAndGet() == 0) {
                System.out.println("Chaos: halting at " + point);
                Runtime.getRuntime().halt(EXIT_CODE);
            }
        }
    }

    private CrashingSettle() {}

    public static void main(String[] args) {
        new SpringApplication(SettleApplication.class, HaltingFaultPoints.class).run(args);
    }
}
