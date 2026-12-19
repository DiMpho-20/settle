package dev.settle.core.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** A tiny HTTP server standing in for a participant bank's /instructions endpoint. */
public final class StubParticipant implements AutoCloseable {

    private final HttpServer server;
    private final List<String> received = new CopyOnWriteArrayList<>();
    private volatile int status = 202;
    private volatile long delayMillis;
    private final String code = "STUB" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);

    private StubParticipant() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/instructions", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            try {
                TimeUnit.MILLISECONDS.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public static StubParticipant start() {
        try {
            return new StubParticipant();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String code() {
        return code;
    }

    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    public StubParticipant respondWith(int status) {
        this.status = status;
        return this;
    }

    public StubParticipant delay(long millis) {
        this.delayMillis = millis;
        return this;
    }

    public List<String> received() {
        return received;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
