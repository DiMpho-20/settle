package dev.settle.simulator;

import dev.settle.messages.CorrelationId;
import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.InstructionNotReceived;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.TransactionStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Sends payments of this bank's customers to Settle until their outcome is known.
 *
 * <p>No answer means nothing: Settle may have credited its customer or never have heard of the payment.
 * Until the instruction expires the bank sends the same message again, which Settle credits once. After
 * that it asks. "Never received" is then final, because Settle credits nothing that arrives after the
 * expiry, and the customer keeps the money.
 */
@Component
class PaymentSender {

    /**
     * What a customer asks for. Everything but the account and the amount can be left out.
     *
     * @param messageId names the payment, so that asking twice makes one; new if left out
     * @param copies how often the message is sent at the same time
     * @param answersLost how many of Settle's answers never reach the bank
     * @param lifetimeMillis how long Settle may credit it; 0 makes it arrive too late
     */
    record Request(String creditorAccount, String amount, String currency, String debtorAccount, String debtorName, String reference,
                   String messageId, String endToEndId, Integer copies, Integer answersLost, Long lifetimeMillis) {

        Request {
            if (creditorAccount == null || amount == null) {
                throw new IllegalArgumentException("creditorAccount and amount are required");
            }
            copies = copies == null ? 1 : copies;
            answersLost = answersLost == null ? 0 : answersLost;
            if (copies < 1 || answersLost < 0 || lifetimeMillis != null && lifetimeMillis < 0) {
                throw new IllegalArgumentException("counts and times cannot be negative, and at least one copy is sent");
            }
        }
    }

    /** An extra copy is sent once. Only one of them goes on until there is an answer. */
    private static final int NOT_REPEATED = 0;
    private static final Logger log = LoggerFactory.getLogger(PaymentSender.class);
    private static final Duration LONGEST_PAUSE = Duration.ofSeconds(2);
    /** Requests to Settle at the same time. The rest wait their turn, so that a long outage does not end in a flood. */
    private static final int MAX_REQUESTS = 32;

    private final SimulatedBank bank;
    private final StatusReportSender scheduler;
    private final SimulatorSettings settings;
    private final SimulatorProperties properties;
    private final String ownToken;
    private final RestClient http;
    private final Semaphore requests = new Semaphore(MAX_REQUESTS);
    private final ConcurrentHashMap<String, AtomicInteger> answersToLose = new ConcurrentHashMap<>();

    PaymentSender(SimulatedBank bank, StatusReportSender scheduler, SimulatorSettings settings, SimulatorProperties properties,
                  @Value("${sim.settle-token:}") String ownToken, RestClient.Builder http) {
        this.bank = bank;
        this.scheduler = scheduler;
        this.settings = settings;
        this.properties = properties;
        this.ownToken = ownToken;
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.requestTimeout());
        factory.setReadTimeout(properties.requestTimeout());
        this.http = http.clone().requestFactory(factory).build();
    }

    /** Records the payment and starts sending it. Asking again with the same id changes nothing. */
    OutgoingPayment send(Request request) {
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        Duration lifetime = request.lifetimeMillis() == null ? properties.paymentLifetime() : Duration.ofMillis(request.lifetimeMillis());
        var instruction = new CreditTransferInstruction(or(request.messageId(), "MSG-" + id), now, or(request.endToEndId(), "E2E-" + id),
                new BigDecimal(request.amount()).setScale(2).toPlainString(), or(request.currency(), "ZAR"),
                or(request.debtorName(), "Customer of " + bank.bankCode()), or(request.debtorAccount(), properties.accounts().getFirst()),
                bank.bankCode(), null, request.creditorAccount(), properties.settleBankCode(), request.reference(), now.plus(lifetime));
        if (bank.send(instruction)) {
            if (request.answersLost() > 0) {
                answersToLose.put(instruction.messageId(), new AtomicInteger(request.answersLost()));
            }
            for (int copy = 1; copy < request.copies(); copy++) {
                scheduler.runLater(() -> attempt(instruction, NOT_REPEATED), Duration.ZERO);
            }
            scheduler.runLater(() -> attempt(instruction, 1), Duration.ZERO);
        }
        return bank.sent(instruction.messageId()).orElseThrow();
    }

    /** A restart finds the payments that had no answer yet and goes on with the same messages. */
    @EventListener(ApplicationReadyEvent.class)
    void resume() {
        bank.unanswered().forEach(instruction -> scheduler.runLater(() -> attempt(instruction, 1), Duration.ZERO));
    }

    private void attempt(CreditTransferInstruction instruction, int attempt) {
        requests.acquireUninterruptibly();
        try {
            attemptNow(instruction, attempt);
        } finally {
            requests.release();
        }
    }

    private void attemptNow(CreditTransferInstruction instruction, int attempt) {
        String id = instruction.messageId();
        if (bank.sent(id).orElseThrow().outcome() != null) {
            return; // another copy got the answer
        }
        boolean ask = !Instant.now().isBefore(instruction.expiryDateTime().plus(properties.clockSkewMargin()));
        try {
            PaymentStatusReport report = ask ? enquire(id) : deliver(instruction);
            if (report == null) {
                log.info("Settle never received {} and will not credit it", id);
            } else if (loseAnswer(id)) {
                throw new RestClientException("simulated: the answer was lost");
            } else {
                log.info("Settle answered {} for {} ({})", report.transactionStatus(), id, report.statusReason());
            }
            bank.concluded(id, report);
        } catch (RuntimeException e) {
            if (attempt == NOT_REPEATED) {
                return;
            }
            Duration pause = Duration.ofMillis(Math.min(LONGEST_PAUSE.toMillis(), 100L << Math.min(attempt, 10)));
            log.warn("No answer for {} after attempt {} ({}), trying again in {}", id, attempt, e.getMessage(), pause);
            scheduler.runLater(() -> attempt(instruction, attempt + 1), pause);
        }
    }

    private PaymentStatusReport deliver(CreditTransferInstruction instruction) {
        try {
            return definite(http.post().uri(url()).contentType(MediaType.APPLICATION_JSON).headers(this::identify).body(instruction)
                    .retrieve().body(PaymentStatusReport.class), instruction.messageId());
        } catch (HttpClientErrorException.BadRequest e) {
            // Settle cannot read it, stored nothing, and will say the same next time.
            return SimulatedBank.report(instruction, TransactionStatus.RJCT, "NARR", "Settle refused the message");
        }
    }

    /** Null if Settle says that it never received the instruction. A 404 that does not say which one is no answer. */
    private PaymentStatusReport enquire(String messageId) {
        try {
            return definite(http.get().uri(url() + "/{id}", messageId).headers(this::identify).retrieve().body(PaymentStatusReport.class),
                    messageId);
        } catch (HttpClientErrorException.NotFound e) {
            var answer = e.getResponseBodyAs(InstructionNotReceived.class);
            if (answer == null || !messageId.equals(answer.originalMessageId())) {
                throw e;
            }
            return null;
        }
    }

    private static PaymentStatusReport definite(PaymentStatusReport report, String messageId) {
        if (report == null || !messageId.equals(report.originalMessageId()) || report.transactionStatus() == TransactionStatus.PDNG) {
            throw new IllegalStateException("not an answer about " + messageId);
        }
        return report;
    }

    private boolean loseAnswer(String messageId) {
        AtomicInteger left = answersToLose.get(messageId);
        return left != null && left.getAndDecrement() > 0;
    }

    private String url() {
        return settings.settleUrl() + "/participants/" + bank.bankCode() + "/instructions";
    }

    private void identify(HttpHeaders headers) {
        String correlationId = MDC.get(CorrelationId.LOG_KEY);
        if (correlationId != null) {
            headers.set(CorrelationId.HEADER, correlationId);
        }
        if (!ownToken.isBlank()) {
            headers.set(StatusReportSender.PARTICIPANT_TOKEN_HEADER, ownToken);
        }
    }

    private static String or(String value, String otherwise) {
        return value == null || value.isBlank() ? otherwise : value;
    }
}
