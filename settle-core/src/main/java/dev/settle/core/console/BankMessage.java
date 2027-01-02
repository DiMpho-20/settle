package dev.settle.core.console;

import java.time.Instant;
import java.util.UUID;

/**
 * One message between Settle and a bank.
 *
 * @param kind INSTRUCTION or ENQUIRY from Settle, REPORT from the bank, or PAYMENT for a payment the bank sent
 * @param what how the bank answered, what it reported, or what became of its payment
 * @param durationMs how long Settle waited for the answer; null for what the bank sent
 * @param paymentId Settle's payment, or the incoming one if the kind is PAYMENT; null for a report that matches none
 */
public record BankMessage(Instant at, Kind kind, String what, Long durationMs, UUID paymentId) {

    public enum Kind { INSTRUCTION, ENQUIRY, REPORT, PAYMENT }
}
