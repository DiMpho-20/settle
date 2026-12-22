package dev.settle.core.payments;

import static dev.settle.core.payments.PaymentState.*;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PaymentStateTest {

    @Test
    void onUsPathIsLegal() {
        assertThat(RECEIVED.canTransitionTo(COMPLETED)).isTrue();
        assertThat(RECEIVED.canTransitionTo(REJECTED)).isTrue();
    }

    @Test
    void terminalStatesNeverChange() {
        for (PaymentState terminal : new PaymentState[] {REJECTED, COMPLETED, REVERSED, SETTLED}) {
            assertThat(terminal.isTerminal()).isTrue();
            for (PaymentState next : PaymentState.values()) {
                assertThat(terminal.canTransitionTo(next)).as("%s -> %s", terminal, next).isFalse();
            }
        }
    }

    @Test
    void timeoutIsNeverTreatedAsFailureDirectly() {
        // UNKNOWN can only be resolved by evidence: routed again, cleared or reversed.
        assertThat(UNKNOWN.canTransitionTo(REJECTED)).isFalse();
        assertThat(ACCEPTED.canTransitionTo(REVERSED)).isFalse();
    }

    @Test
    void onlyPaymentsWaitingOnAnotherBankAreInFlight() {
        assertThat(PaymentState.values()).filteredOn(PaymentState::isInFlight)
                .containsExactly(ACCEPTED, ROUTED, UNKNOWN);
    }

    @Test
    void cannotSkipStraightToSettlement() {
        assertThat(RECEIVED.canTransitionTo(SETTLED)).isFalse();
        assertThat(ROUTED.canTransitionTo(SETTLED)).isFalse();
    }
}
