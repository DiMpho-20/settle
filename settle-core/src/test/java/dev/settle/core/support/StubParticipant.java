package dev.settle.core.support;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import java.util.function.UnaryOperator;

/** A tiny HTTP server standing in for a participant bank's /instructions endpoints. */
public final class StubParticipant implements AutoCloseable {

    private final HttpServer server;
    private final List<String> received = new CopyOnWriteArrayList<>();
    private volatile int status = 202;
    private volatile long delayMillis;
    private volatile int answerSize;
    private volatile ToIntFunction<String> onInstruction;
    private final List<String> enquiries = new CopyOnWriteArrayList<>();
    private volatile UnaryOperator<String> enquiryBody = id -> "";
    private volatile int enquiryStatus = 503;
    private final List<String> statementRequests = new CopyOnWriteArrayList<>();
    private volatile Supplier<String> statement = () -> null;
    private volatile Stall stall = Stall.NONE;
    private volatile boolean closed;
    private final AtomicInteger abandoned = new AtomicInteger();
    private final String code = "STUB" + ThreadLocalRandom.current().nextInt(1_000_000, 9_999_999);

    /** How an answer stops after its status, its headers and the first byte of its body. */
    public enum Stall {
        NONE,
        /** Nothing more comes, and the connection stays open. */
        SILENT,
        /** One more byte comes every now and then, so the connection is never idle for long. */
        TRICKLE
    }

    private StubParticipant() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/" + code + "/instructions", exchange -> {
            if (exchange.getRequestMethod().equals("GET")) {
                String id = exchange.getRequestURI().getPath().substring(("/" + code + "/instructions/").length());
                enquiries.add(id);
                if (stalled(exchange, enquiryStatus)) {
                    return;
                }
                byte[] body = enquiryBody.apply(id).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(enquiryStatus, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
                return;
            }
            String instruction = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            received.add(instruction);
            if (stalled(exchange, status)) {
                return;
            }
            int answer = onInstruction == null ? status : onInstruction.applyAsInt(instruction);
            try {
                TimeUnit.MILLISECONDS.sleep(delayMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(answer, answerSize == 0 ? -1 : answerSize);
            exchange.getResponseBody().write(new byte[answerSize]);
            exchange.close();
        });
        server.createContext("/" + code + "/statements", exchange -> {
            statementRequests.add(exchange.getRequestURI().getRawQuery());
            if (stalled(exchange, 200)) {
                return;
            }
            String statement = this.statement.get();
            byte[] body = statement == null ? new byte[0] : statement.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statement == null ? 503 : 200, body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    /** Sends half an answer if told to, and holds the connection until told otherwise or closed. */
    private boolean stalled(HttpExchange exchange, int status) throws IOException {
        if (stall == Stall.NONE) {
            return false;
        }
        exchange.sendResponseHeaders(status, 10_000);
        try {
            OutputStream body = exchange.getResponseBody();
            body.write('{');
            body.flush();
            while (stall != Stall.NONE && !closed) {
                TimeUnit.MILLISECONDS.sleep(50);
                if (stall == Stall.TRICKLE) {
                    body.write(' ');
                    body.flush();
                }
            }
        } catch (IOException e) {
            abandoned.incrementAndGet(); // the caller closed its side
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
        return true;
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

    /**
     * Contains the code, because a later stub can get the port of one that was closed. Settle still
     * asks the closed bank for statements, and those requests must not count as the new one's.
     */
    public String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort() + "/" + code;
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

    /** Answers every instruction with a body of this many bytes instead of none. */
    public StubParticipant answerSize(int bytes) {
        this.answerSize = bytes;
        return this;
    }

    public StubParticipant delay(long millis) {
        this.delayMillis = millis;
        return this;
    }

    /** Every answer, whatever was asked, stops halfway from now on. {@code NONE} ends those that are held. */
    public StubParticipant stall(Stall stall) {
        this.stall = stall;
        return this;
    }

    /** Stalled answers whose connection the caller closed. Noticed only while trickling. */
    public int abandoned() {
        return abandoned.get();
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
        closed = true;
        server.stop(0);
    }
}
