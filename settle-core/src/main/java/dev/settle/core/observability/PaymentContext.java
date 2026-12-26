package dev.settle.core.observability;

import dev.settle.messages.CorrelationId;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.transport.Kind;
import io.micrometer.observation.transport.ReceiverContext;
import io.micrometer.observation.transport.SenderContext;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Keeps a payment's log lines and trace together although different threads, and after a crash
 * different processes, work on it. The submission stores its correlation id and trace context
 * with the payment, and later work picks both up from there.
 */
@Component
public class PaymentContext {

    static final String PAYMENT_ID = "paymentId";
    private static final String TRACEPARENT = "traceparent";

    /** @param traceparent W3C trace context, or null if the submission was not traced */
    public record Origin(String correlationId, String traceparent) {}

    private final ObservationRegistry observations;
    private final JdbcClient jdbc;

    public PaymentContext(ObservationRegistry observations, JdbcClient jdbc) {
        this.observations = observations;
        this.jdbc = jdbc;
    }

    /** Runs a submission. {@code work} must store the origin it is given with the payment. */
    public <T> T submit(String paymentType, Function<Origin, T> work) {
        Map<String, String> carrier = new HashMap<>();
        var context = new SenderContext<Map<String, String>>(Map::put, Kind.PRODUCER);
        context.setCarrier(carrier);
        String correlationId = CorrelationId.acceptOrCreate(MDC.get(CorrelationId.LOG_KEY));
        try (var ignored = put(CorrelationId.LOG_KEY, correlationId)) {
            return Observation.createNotStarted("settle.payment.submit", () -> context, observations)
                    .contextualName("submit payment")
                    .lowCardinalityKeyValue("type", paymentType)
                    .highCardinalityKeyValue(CorrelationId.LOG_KEY, correlationId)
                    .observe(() -> work.apply(new Origin(correlationId, carrier.get(TRACEPARENT))));
        }
    }

    /**
     * Runs a later step for the payment as part of the trace that submitted it.
     *
     * @param step names the step in metrics and traces, for example {@code settle.outbox.attempt}
     */
    public void resume(String step, UUID paymentId, Runnable work) {
        Origin origin = originOf(paymentId);
        var context = new ReceiverContext<Map<String, String>>(Map::get, Kind.CONSUMER);
        context.setCarrier(origin.traceparent() == null ? Map.of() : Map.of(TRACEPARENT, origin.traceparent()));
        try (var ignored = logAs(paymentId, origin)) {
            Observation.createNotStarted(step, () -> context, observations)
                    .highCardinalityKeyValue(CorrelationId.LOG_KEY, origin.correlationId())
                    .highCardinalityKeyValue(PAYMENT_ID, paymentId.toString())
                    .observe(work);
        }
    }

    /** Until closed, log lines of this thread carry the payment's id and correlation id. */
    public Scope about(UUID paymentId) {
        return logAs(paymentId, originOf(paymentId));
    }

    private Origin originOf(UUID paymentId) {
        return jdbc.sql("SELECT coalesce(correlation_id, id::text) AS correlation_id, traceparent FROM payment WHERE id = ?")
                .param(paymentId)
                .query((rs, row) -> new Origin(rs.getString("correlation_id"), rs.getString("traceparent")))
                .optional()
                .orElseGet(() -> new Origin(paymentId.toString(), null));
    }

    private static Scope logAs(UUID paymentId, Origin origin) {
        Scope correlation = put(CorrelationId.LOG_KEY, origin.correlationId());
        Scope payment = put(PAYMENT_ID, paymentId.toString());
        return () -> {
            payment.close();
            correlation.close();
        };
    }

    /** Like {@link MDC#putCloseable}, but puts back what was there: a request has its own id around this. */
    private static Scope put(String key, String value) {
        String outer = MDC.get(key);
        MDC.put(key, value);
        return () -> {
            if (outer == null) {
                MDC.remove(key);
            } else {
                MDC.put(key, outer);
            }
        };
    }

    /** Ends without throwing, unlike a plain {@link AutoCloseable}. */
    @FunctionalInterface
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }
}
