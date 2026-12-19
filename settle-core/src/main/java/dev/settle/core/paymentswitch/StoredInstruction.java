package dev.settle.core.paymentswitch;

import java.util.UUID;

/** An outgoing instruction as stored before it is sent: its message id never changes. */
public record StoredInstruction(UUID messageId, UUID paymentId, String participantCode, String payload) {}
