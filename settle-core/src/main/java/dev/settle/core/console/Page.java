package dev.settle.core.console;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * One page of a list, and where the next one starts. Lists go on from the last row that was seen and
 * not from a number of rows, so rows that arrive meanwhile neither repeat nor hide any.
 *
 * @param next pass it back as {@code cursor}; null on the last page
 */
public record Page<T>(List<T> items, String next) {

    public static final int MAX_SIZE = 100;

    /** Thrown for a cursor that no list has given out. */
    public static class InvalidCursorException extends IllegalArgumentException {
        InvalidCursorException() {
            super("cursor must be the \"next\" of an earlier page");
        }
    }

    /** @param rows up to one more than {@code size}, which tells whether there is another page */
    static <T> Page<T> of(List<T> rows, int size, java.util.function.Function<T, String> cursor) {
        return rows.size() <= size ? new Page<>(rows, null)
                : new Page<>(List.copyOf(rows.subList(0, size)), cursor.apply(rows.get(size - 1)));
    }

    /** A place in a list of payments: PostgreSQL keeps times to the microsecond. */
    record PaymentCursor(Instant createdAt, UUID id) {

        String text() {
            ByteBuffer bytes = ByteBuffer.allocate(24).putLong(ChronoUnit.MICROS.between(Instant.EPOCH, createdAt))
                    .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes.array());
        }

        static PaymentCursor read(String text) {
            ByteBuffer bytes = decode(text, 24);
            return new PaymentCursor(Instant.EPOCH.plus(bytes.getLong(), ChronoUnit.MICROS), new UUID(bytes.getLong(), bytes.getLong()));
        }
    }

    static String number(long id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(ByteBuffer.allocate(8).putLong(id).array());
    }

    static long number(String text) {
        return decode(text, 8).getLong();
    }

    private static ByteBuffer decode(String text, int length) {
        byte[] bytes;
        try {
            bytes = Base64.getUrlDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            throw new InvalidCursorException();
        }
        if (bytes.length != length) {
            throw new InvalidCursorException();
        }
        return ByteBuffer.wrap(bytes);
    }
}
