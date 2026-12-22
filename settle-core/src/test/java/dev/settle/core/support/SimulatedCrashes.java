package dev.settle.core.support;

import dev.settle.core.faults.FaultPoints;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Stops whatever thread next reaches an armed point, once. The error is not an exception the
 * application handles, so nothing after that point runs and open transactions roll back: what a
 * crash leaves in the database.
 */
@Component
@Primary
public class SimulatedCrashes extends FaultPoints {

    public static final class Crash extends Error {
        Crash(Point point) {
            super("simulated crash at " + point);
        }
    }

    private final AtomicReference<Point> armed = new AtomicReference<>();

    public void crashAt(Point point) {
        armed.set(point);
    }

    public void disarm() {
        armed.set(null);
    }

    public boolean happened() {
        return armed.get() == null;
    }

    @Override
    public void reach(Point point) {
        if (armed.compareAndSet(point, null)) {
            throw new Crash(point);
        }
    }
}
