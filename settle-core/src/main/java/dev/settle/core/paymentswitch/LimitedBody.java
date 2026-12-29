package dev.settle.core.paymentswitch;

import java.io.IOException;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import org.springframework.util.unit.DataSize;

/**
 * Passes an answer on while it arrives, up to a number of bytes. One byte more ends it: the call
 * fails, its connection is closed and what was read is dropped. See ADR-0013.
 *
 * <p>The JDK's {@code BodyHandlers.limiting} does the same, but its failure is a plain
 * {@link IOException} that only its text tells apart from a lost connection.
 */
final class LimitedBody<T> implements BodySubscriber<T> {

    static final class TooLargeException extends IOException {
        TooLargeException(int status, long limit) {
            super("HTTP " + status + " with an answer of more than " + limit + " bytes");
        }
    }

    private final BodySubscriber<T> body;
    private final int status;
    private final long limit;
    private Flow.Subscription subscription;
    private long received;
    private boolean exceeded;

    private LimitedBody(BodySubscriber<T> body, int status, long limit) {
        this.body = body;
        this.status = status;
        this.limit = limit;
    }

    static <T> BodyHandler<T> of(BodyHandler<T> handler, DataSize limit) {
        return response -> new LimitedBody<>(handler.apply(response), response.statusCode(), limit.toBytes());
    }

    @Override
    public CompletionStage<T> getBody() {
        return body.getBody();
    }

    @Override
    public void onSubscribe(Flow.Subscription subscription) {
        this.subscription = subscription;
        body.onSubscribe(subscription);
    }

    @Override
    public void onNext(List<ByteBuffer> buffers) {
        if (exceeded) {
            return; // was already on its way when the call was cancelled
        }
        for (ByteBuffer buffer : buffers) {
            received += buffer.remaining();
        }
        if (received > limit) {
            exceeded = true;
            subscription.cancel();
            body.onError(new TooLargeException(status, limit));
        } else {
            body.onNext(buffers);
        }
    }

    @Override
    public void onError(Throwable failure) {
        if (!exceeded) {
            body.onError(failure);
        }
    }

    @Override
    public void onComplete() {
        if (!exceeded) {
            body.onComplete();
        }
    }
}
