package dev.settle.core.payments;

import java.time.Instant;
import java.util.Currency;

/**
 * Decides when a payment cleared, or an incoming one was credited, and which settlement cycle that puts it in. Implemented by the
 * settlement module, so that payments do not depend on it.
 */
public interface ClearingCycles {

    record Clearing(long cycleId, Instant clearedAt) {}

    /**
     * The current time and the open cycle it falls in. That cycle cannot be settled until the
     * caller's transaction ends, so the payment is either in it when it settles or in a later one.
     */
    Clearing clearNow(Currency currency);
}
