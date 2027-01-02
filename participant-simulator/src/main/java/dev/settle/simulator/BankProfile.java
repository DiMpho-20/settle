package dev.settle.simulator;

/** What a bank is usually like. {@link Behaviour} changes it for a while. */
public enum BankProfile {

    /** Decides at once. */
    RELIABLE(Behaviour.WELL_BEHAVED),
    /** Says that it is still working on it, and decides after five seconds. */
    SLOW(new Behaviour(null, null, 5_000L, null, null, null, null, null, null, null)),
    /** Turns every payment away, for example because it is closing down. */
    REJECTING(new Behaviour(null, null, null, "MS03", null, null, null, null, null, null)),
    /** Answers every request with an error. */
    UNAVAILABLE(new Behaviour(Behaviour.InstructionFault.UNAVAILABLE, null, null, null, null, null, null, true,
            Behaviour.StatementFault.UNAVAILABLE, null));

    private final Behaviour behaviour;

    BankProfile(Behaviour behaviour) {
        this.behaviour = behaviour;
    }

    Behaviour behaviour() {
        return behaviour;
    }
}
