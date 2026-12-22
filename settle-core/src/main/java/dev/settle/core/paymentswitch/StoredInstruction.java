package dev.settle.core.paymentswitch;

import java.time.Instant;
import java.util.UUID;

/**
 * An outgoing instruction as stored before it is sent: its message id never changes.
 *
 * @param expiresAt when the participant must stop accepting it; null for instructions that predate expiry
 */
public record StoredInstruction(UUID messageId, UUID paymentId, String participantCode, String payload, Instant expiresAt) {}
