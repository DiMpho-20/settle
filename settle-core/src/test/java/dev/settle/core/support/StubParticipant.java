package dev.settle.core.support;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;

/** A tiny HTTP server standing in for a participant bank's /instructions endpoints. */
public final class StubParticipant implements AutoCloseable {

    private final HttpServer server;
    private final List<String> received = new CopyOnWriteArrayList<>();
    private volatile int status = 202;
    private volatile long delayMillis;
    private volatile ToIntFunction<String> onInstruction;
    private final List<String> enquiries = new CopyOnWriteArrayList<>();
    private volatile UnaryOperator<String> enquiryBody = id -> "";
    private volatile int enquiryStatus = 503;
    private final List<String> statementRequests = new CopyOnWriteArrayList<>();
    private volatile Supplier<String> statement = () -> null;
    private final String code = "STUB" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);

    private StubParticipant() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/instructions", exchange -> {
            if (exchange.getRequestMethod().equals("GET")) {
                String id = exchange.getRequestURI().getPath().substring("/instructions/".length());
                enquiries.add(id);
                byte[] body = enquiryBody.apply(id).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(enquiryStatus, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            String instruction = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(instruction);
            int answer = onInstruction == null ? status : onInstruction.applyAsInt(instruction);
            try {
                TimeUnit.MILLISECONDS.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(answer, -1);
            exchange.close();
        });
        server.createContext("/statements", exchange -> {
            statementRequests.add(exchange.getRequestURI().getRawQuery());
            String statement = this.statement.get();
            byte[] body = statement == null ? new byte[0] : statement.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statement == null ? 503 : 200, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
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

    /** Decides the HTTP status for each instruction from its body, instead of a fixed one. */
    public StubParticipant onInstruction(ToIntFunction<String> decide) {
        this.onInstruction = decide;
        return this;
    }

    public StubParticipant delay(long millis) {
        this.delayMillis = millis;
        return this;
    }

    /** Answers status enquiries with this status and a body built from the message id asked about. */
    public StubParticipant answerEnquiries(int status, UnaryOperator<String> body) {
        this.enquiryBody = body;
        this.enquiryStatus = status;
        return this;
    }

    /** For a body function that also decides the status; call it from there. */
    public void enquiryStatus(int status) {
        this.enquiryStatus = status;
    }

    public StubParticipant neverReceivedAnything() {
        return answerEnquiries(404, id -> "{\"originalMessageId\":\"" + id + "\"}");
    }

    /** Answers requests for a statement with this body, or with 503 if it supplies null. */
    public StubParticipant answerStatements(Supplier<String> statement) {
        this.statement = statement;
        return this;
    }

    /** The query of every request for a statement so far. */
    public List<String> statementRequests() {
        return statementRequests;
    }

    /** The message ids asked about so far. */
    public List<String> enquiries() {
        return enquiries;
    }

    public List<String> received() {
        return received;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
