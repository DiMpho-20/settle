package dev.settle.core.console;

import java.util.List;
import java.util.Map;

/**
 * What went on between Settle and one bank in the last 24 hours, as Settle has recorded it.
 *
 * @param outgoing payments to the bank, by the state they are in now
 * @param incoming payments from the bank, by state
 * @param owed what has cleared and not been settled, for each currency: positive if Settle pays the bank
 */
public record BankActivity(Map<String, Long> outgoing, Map<String, Long> incoming, List<Desk.Amount> owed) {}
