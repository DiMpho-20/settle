package dev.settle.core.payments;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Payment lifecycle states and the legal transitions between them (invariant P3). SETTLED is not
 * reached yet; settlement arrives in Phase 8. See the state diagram in docs/architecture/domain-model.md.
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

    /** Whether the payer's money is in transit while Settle waits on another bank. */
    public boolean isInFlight() {
        return this == ACCEPTED || this == ROUTED || this == UNKNOWN;
    }

    public boolean isTerminal() {
        return !ALLOWED.containsKey(this);
    }
}
