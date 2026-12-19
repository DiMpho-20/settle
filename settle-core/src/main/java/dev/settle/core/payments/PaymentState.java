package dev.settle.core.payments;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Payment lifecycle states and the legal transitions between them (invariant P3). Only the on-us
 * path is used in Phase 3; the off-us states are declared now so the database and the state
 * machine agree from the start. See the state diagram in docs/DOMAIN_MODEL.md.
 */
public enum PaymentState {
    RECEIVED,
    REJECTED,
    COMPLETED,
    ACCEPTED,
    ROUTED,
    UNKNOWN,
    CLEARED,
    REVERSED,
    SETTLED;

    private static final Map<PaymentState, Set<PaymentState>> ALLOWED = Map.of(
            RECEIVED, EnumSet.of(REJECTED, ACCEPTED, COMPLETED),
            ACCEPTED, EnumSet.of(ROUTED, UNKNOWN),
            ROUTED, EnumSet.of(UNKNOWN, CLEARED, REVERSED),
            UNKNOWN, EnumSet.of(ROUTED, CLEARED, REVERSED),
            CLEARED, EnumSet.of(SETTLED));

    public boolean canTransitionTo(PaymentState next) {
        return ALLOWED.getOrDefault(this, EnumSet.noneOf(PaymentState.class)).contains(next);
    }

    public boolean isTerminal() {
        return !ALLOWED.containsKey(this);
    }
}
