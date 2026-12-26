package dev.settle.messages;

import java.util.UUID;
import java.util.regex.Pattern;

/** The id that ties together everything Settle and the banks log about one payment. */
public final class CorrelationId {

    /** Carries the id on every request between Settle, its clients and the banks. */
    public static final String HEADER = "Correlation-Id";

    /** The name of the id in log lines. */
    public static final String LOG_KEY = "correlationId";

    /** Strict, because the id comes from outside and goes into logs and headers. */
    private static final Pattern ALLOWED = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private CorrelationId() {}

    /** The id the caller sent, or a new one if there is none or it is not usable. */
    public static String acceptOrCreate(String sent) {
        return sent != null && ALLOWED.matcher(sent).matches() ? sent : UUID.randomUUID().toString();
    }
}
