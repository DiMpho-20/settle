package dev.settle.core.incoming;

import java.util.List;
import org.springframework.stereotype.Component;

/** What settlement needs to know about, and do to, the incoming payments of one cycle. */
@Component
public class IncomingInCycle {

    /** What a bank sent in the cycle: how many payments, and how much it owes for them. */
    public record Received(String bankCode, int payments, long minorUnits) {}

    private final IncomingPaymentRepository payments;

    IncomingInCycle(IncomingPaymentRepository payments) {
        this.payments = payments;
    }

    /** Per bank, in code order. Banks that sent nothing are left out. */
    public List<Received> received(long cycleId) {
        return payments.received(cycleId);
    }

    /** Moves every credited payment of the cycle to SETTLED. Returns how many. */
    public int markSettled(long cycleId) {
        return payments.markSettled(cycleId);
    }
}
