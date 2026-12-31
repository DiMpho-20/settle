package dev.settle.core.chaos;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Clients that keep paying while things break, here and at the other bank. Each payment has one idempotency key, and a client
 * repeats its request, each time to another Settle, until it gets a definite answer, as a careful real client would. Some
 * requests are repeated even after an answer.
 */
final class Workload implements AutoCloseable {

    /** What a client asked for and the payment it was told about. */
    record Placed(String key, long payer, Long payee, String bankAccount, long minorUnits, String paymentId) {}

    /** A payment that a customer of the bank makes to {@code payee}, whatever becomes of it. */
    record Sent(String messageId, String endToEndId, long payee, long minorUnits) {}

    static final int CLIENTS = 8;
    static final int CLIENTS_OF_THE_BANK = 3;

    private final List<RestClient> settles;
    private final String bankCode;
    private final List<Long> accounts;
    private final List<String> bankAccounts;
    private final RestClient bank;
    private final Map<Long, String> accountCodes;
    private final String debtorAccount;
    private final ExecutorService clients = Executors.newFixedThreadPool(CLIENTS + CLIENTS_OF_THE_BANK);
    private final ConcurrentLinkedQueue<Sent> sent = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Placed> placed = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> problems = new ConcurrentLinkedQueue<>();
    private final AtomicLong retries = new AtomicLong();
    private volatile boolean stopping;

    Workload(List<String> settleUrls, String bankCode, Map<Long, String> accountCodes, List<String> bankAccounts,
             String bankUrl, String debtorAccount) {
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(1));
        requests.setReadTimeout(Duration.ofSeconds(3));
        this.settles = settleUrls.stream().map(url -> RestClient.builder().baseUrl(url).requestFactory(requests)
                .defaultStatusHandler(HttpStatusCode::isError, (request, response) -> {}).build()).toList();
        this.bankCode = bankCode;
        this.bank = RestClient.builder().baseUrl(bankUrl).requestFactory(requests).build();
        this.accountCodes = accountCodes;
        this.debtorAccount = debtorAccount;
        this.accounts = List.copyOf(accountCodes.keySet());
        this.bankAccounts = bankAccounts;
    }

    void start(long seed) {
        startAtTheBank(seed);
        for (int i = 0; i < CLIENTS; i++) {
            Random random = new Random(seed * 31 + i);
            String client = seed + "-" + i;
            clients.submit(() -> {
                try {
                    for (int n = 0; !stopping; n++) {
                        payOne(random, client + "-" + n);
                        Thread.sleep(random.nextInt(40));
                    }
                } catch (Exception e) {
                    problems.add("client " + client + " stopped: " + e);
                }
            });
        }
    }

    private void startAtTheBank(long seed) {
        for (int i = 0; i < CLIENTS_OF_THE_BANK; i++) {
            Random random = new Random(seed * 37 + i);
            String client = seed + "-bank-" + i;
            clients.submit(() -> {
                try {
                    String reference = null;
                    for (int n = 0; !stopping; n++) {
                        // Now and then for a payment that was made before, as a bank does that has forgotten its first message.
                        reference = reference != null && random.nextInt(10) == 0 ? reference : "E2E-" + client + "-" + n;
                        sendOne(random, "MSG-" + client + "-" + n, reference);
                        Thread.sleep(random.nextInt(100));
                    }
                } catch (Exception e) {
                    problems.add("client " + client + " stopped: " + e);
                }
            });
        }
    }

    /** The customer asks its bank until the bank has written the payment down. The rest is between the banks. */
    private void sendOne(Random random, String messageId, String reference) throws InterruptedException {
        long payee = accounts.get(random.nextInt(accounts.size()));
        long minorUnits = 1 + random.nextInt(500);
        String account = random.nextInt(12) == 0 ? "CUST-NOBODY" : accountCodes.get(payee);
        Map<String, Object> body = Map.of("messageId", messageId, "endToEndId", reference, "creditorAccount", account,
                "debtorAccount", debtorAccount, "amount", BigDecimal.valueOf(minorUnits, 2).toPlainString(),
                "copies", 1 + random.nextInt(3), "answersLost", random.nextInt(3));
        while (true) {
            try {
                bank.post().uri("/payments").contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toBodilessEntity();
                sent.add(new Sent(messageId, reference, payee, minorUnits));
                return;
            } catch (RestClientException e) {
                retries.incrementAndGet();
                Thread.sleep(100);
            }
        }
    }

    private void payOne(Random random, String key) throws InterruptedException {
        long payer = accounts.get(random.nextInt(accounts.size()));
        long minorUnits = 1 + random.nextInt(500);
        Long payee = null;
        String bankAccount = null;
        Map<String, Object> body = new HashMap<>(Map.of("payerAccountId", payer, "currency", "ZAR",
                "amount", BigDecimal.valueOf(minorUnits, 2).toPlainString()));
        if (random.nextInt(10) < 3) {
            do {
                payee = accounts.get(random.nextInt(accounts.size()));
            } while (payee == payer);
            body.put("payeeAccountId", payee);
        } else {
            bankAccount = random.nextInt(8) == 0 ? "NO-SUCH-ACCOUNT" : bankAccounts.get(random.nextInt(bankAccounts.size()));
            body.put("beneficiary", Map.of("bankCode", bankCode, "accountNumber", bankAccount, "name", "Chaos"));
        }
        String id = submit(key, body);
        if (random.nextInt(10) == 0) {
            String again = submit(key, body);
            if (!again.equals(id)) {
                problems.add("key " + key + " returned payment " + id + " and then " + again);
            }
        }
        placed.add(new Placed(key, payer, payee, bankAccount, minorUnits, id));
    }

    /** Repeats the request until Settle answers it. Anything unclear is simply asked again. */
    private String submit(String key, Map<String, Object> body) throws InterruptedException {
        for (int attempt = ThreadLocalRandom.current().nextInt(settles.size()); ; attempt++) {
            try {
                ResponseEntity<Map> response = settles.get(attempt % settles.size()).post().uri("/payments").header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().toEntity(Map.class);
                int status = response.getStatusCode().value();
                if (status == 201 || status == 202) {
                    return (String) response.getBody().get("id");
                }
                if (status < 500 && status != 409) {
                    throw new IllegalStateException("HTTP " + status + ": " + response.getBody());
                }
            } catch (RestClientException e) {
                // No usable answer: the payment may or may not exist.
            }
            retries.incrementAndGet();
            Thread.sleep(100);
        }
    }

    /** Starts no new payments and waits for the open ones to be answered. */
    void finish(Duration limit) throws InterruptedException {
        stopping = true;
        clients.shutdown();
        if (!clients.awaitTermination(limit.toMillis(), TimeUnit.MILLISECONDS)) {
            problems.add("clients still had no answer after " + limit);
        }
    }

    List<Placed> placed() {
        return List.copyOf(placed);
    }

    List<Sent> sent() {
        return List.copyOf(sent);
    }

    List<String> problems() {
        return new ArrayList<>(problems);
    }

    long retries() {
        return retries.get();
    }

    @Override
    public void close() {
        clients.shutdownNow();
    }
}
