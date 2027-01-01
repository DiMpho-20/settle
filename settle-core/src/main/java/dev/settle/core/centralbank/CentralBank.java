package dev.settle.core.centralbank;

import java.util.Currency;
import java.util.Map;
import java.util.TreeMap;

/** What Settle can ask of the central bank. */
public interface CentralBank {

    /**
     * @param reference names the settlement; the same one again is the same settlement
     * @param positions what each bank receives (positive) or pays (negative), which adds up to nothing
     */
    record Request(String reference, Currency currency, Map<String, Long> positions) {

        public Request {
            positions = new TreeMap<>(positions);
            if (positions.values().stream().reduce(0L, Math::addExact) != 0) {
                throw new IllegalArgumentException(reference + " does not add up to nothing: " + positions);
            }
        }
    }

    /** @param reason why it was refused; null if it was confirmed */
    record Answer(boolean confirmed, String reason) {}

    /** Nobody knows then whether the money moved. Asking again with the same reference tells. */
    class NoAnswerException extends RuntimeException {
        public NoAnswerException(String message) {
            super(message);
        }
    }

    /**
     * Moves the money, at most once for a reference. A request it has confirmed before is confirmed again
     * and moves nothing. A refused one can be asked again.
     *
     * @throws NoAnswerException if no answer arrives
     */
    Answer settle(Request request);
}
