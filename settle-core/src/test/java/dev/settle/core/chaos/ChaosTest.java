package dev.settle.core.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import dev.settle.core.api.EndToEndClient;
import dev.settle.core.faults.FaultPoints;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.invariants.Violation;
import dev.settle.core.support.IsolatedDatabase;
import dev.settle.core.support.JvmProcess;
import dev.settle.core.support.PostgresTestcontainer;
import dev.settle.core.support.SimulatedBankProcess;
import dev.settle.simulator.ParticipantSimulatorApplication;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

/**
 * Everything failing at random. Two Settles on one database and a simulated bank run as separate processes, clients
 * of both keep paying each other, and a schedule drawn from a seed kills both processes, halts Settle between two
 * steps, breaks the network to the bank and to the database, and makes the bank misbehave. Then
 * the faults stop, Settle gets a bounded time to finish, and every record has to agree: the
 * invariants, what clients were told, what the bank really credited and debited, what the two paid each
 * other, and the bank's own statements.
 *
 * <p>Run with {@code ./mvnw -pl settle-core -am verify -Pchaos}. Options: {@code -Dsettle.chaos.seconds},
 * {@code -Dsettle.chaos.runs} and {@code -Dsettle.seed}. A seed repeats the requests and the
 * schedule of faults; how threads interleave still differs between runs.
 */
@Tag("chaos")
class ChaosTest {

    static final Duration FAULTS = Duration.ofSeconds(Integer.getInteger("settle.chaos.seconds", 30));
    /** V1 and V2: everything must be finished this long after the last fault. */
    static final Duration QUIET = Duration.ofSeconds(60);
    static final String BANK = "SIMA";
    static final List<String> BANK_ACCOUNTS = List.of("B-1", "B-2", "B-3");
    /** Pays the customers of Settle, and is paid by nobody. */
    static final String DEBTOR = "B-9";
    static final int PAYERS = 6;
    static final long OPENING_BALANCE = 200_000;

    private final Map<String, Integer> faults = new TreeMap<>();

    static LongStream seeds() {
        long first = Long.getLong("settle.seed", System.currentTimeMillis());
        return LongStream.range(first, first + Integer.getInteger("settle.chaos.runs", 1));
    }

    @ParameterizedTest(name = "seed {0}")
    @MethodSource("seeds")
    void nothingIsLostOrPaidTwice(long seed) throws Exception {
        System.out.println("ChaosTest seed=" + seed + ", " + FAULTS.toSeconds() + "s of faults");
        Path directory = Files.createDirectories(Path.of("target", "chaos", "seed-" + seed));
        Files.deleteIfExists(directory.resolve("bank.jsonl"));
        URI database = URI.create(PostgresTestcontainer.jdbcUrl().substring("jdbc:".length()));
        int settlePort = freePort();
        int otherPort = freePort();
        int bankPort = freePort();

        try (IsolatedDatabase isolated = IsolatedDatabase.create(4);
             FlakyLink databaseLink = new FlakyLink(database.getHost(), database.getPort());
             FlakyLink bankLink = new FlakyLink("localhost", bankPort);
             FlakyLink gateway = new FlakyLink("localhost", settlePort, otherPort);
             JvmProcess bank = bank(bankPort, gateway.port(), directory);
             JvmProcess settle = settle(settlePort, databaseLink, bankLink, isolated.name(), directory, "settle.log");
             JvmProcess other = settle(otherPort, databaseLink, bankLink, isolated.name(), directory, "settle-2.log")) {
            bank.start(Map.of());
            settle.start(crashPoint(new Random(~seed)));
            other.start(crashPoint(new Random(~seed * 31)));
            assertThat(bank.awaitReady(Duration.ofSeconds(60))).as("the bank starts").isTrue();
            assertThat(settle.awaitReady(Duration.ofSeconds(60))).as("Settle starts").isTrue();
            assertThat(other.awaitReady(Duration.ofSeconds(60))).as("the second Settle starts").isTrue();
            EndToEndClient client = new EndToEndClient(RestClient.create(settle.url()));
            List<Long> payers = new ArrayList<>();
            for (int i = 0; i < PAYERS; i++) {
                payers.add(client.openAccount("2000.00"));
            }

            Map<Long, String> codes = new TreeMap<>();
            payers.forEach(payer -> codes.put(payer, isolated.jdbc().sql("SELECT code FROM account WHERE id = ?").param(payer)
                    .query(String.class).single()));

            try (Workload workload = new Workload(List.of(settle.url(), other.url()), BANK, codes, BANK_ACCOUNTS, bank.url(), DEBTOR)) {
                workload.start(seed);
                breakThings(new Random(seed), settle, other, bank, databaseLink, bankLink, gateway);

                Duration recovery = recover(isolated.jdbc(), workload, List.of(settle, other), bank, databaseLink, bankLink, gateway);

                List<String> wrong = whatIsWrong(isolated.jdbc(), workload, payers, bank);
                report(seed, isolated.jdbc(), workload, recovery, wrong);
                assertThat(wrong).as("seed %d; logs in %s", seed, directory.toAbsolutePath()).isEmpty();
                assertThat(workload.placed()).as("the run did something").hasSizeGreaterThan(20);
                assertThat(workload.sent()).as("in both directions").hasSizeGreaterThan(20);
            }
        }
    }

    private void breakThings(Random random, JvmProcess first, JvmProcess second, JvmProcess bank,
                             FlakyLink databaseLink, FlakyLink bankLink, FlakyLink gateway) throws InterruptedException {
        long end = System.nanoTime() + FAULTS.toNanos();
        while (System.nanoTime() < end) {
            Thread.sleep(300 + random.nextInt(1_000));
            // Drawn every time, so that the schedule does not depend on what has crashed by itself.
            int fault = random.nextInt(15);
            long pause = 100 + random.nextInt(900);
            Map<String, String> crashPoint = crashPoint(random);
            JvmProcess settle = random.nextBoolean() ? first : second;
            Map<String, Object> behaviour = behaviour(random);
            // Start-up is interrupted too, but not every time: then Settle would hardly ever run.
            boolean interruptStart = random.nextInt(4) == 0;
            if ((fault == 0 || fault == 5 || fault == 6) && !interruptStart && !settle.isReady()) {
                continue;
            }
            if (fault == 1 && !interruptStart && bank.isAlive() && !bank.isReady()) {
                continue;
            }
            switch (fault) {
                case 0 -> {
                    count("Settle killed");
                    settle.kill();
                }
                case 1 -> {
                    count("bank killed");
                    bank.kill();
                }
                case 2 -> {
                    count("bank unreachable");
                    bankLink.takeDown();
                    Thread.sleep(pause);
                }
                case 3 -> {
                    count("bank connections cut");
                    bankLink.cut();
                }
                case 4 -> {
                    count("bank link slow");
                    bankLink.delay(pause / 2);
                    Thread.sleep(pause);
                }
                case 5 -> {
                    count("database connections cut");
                    databaseLink.cut();
                }
                case 6 -> {
                    count("database unreachable");
                    databaseLink.takeDown();
                    Thread.sleep(pause);
                }
                case 7, 8 -> behave(bank, Map.of());
                case 9 -> {
                    count("bank answers cut short");
                    bankLink.stallAnswers();
                    Thread.sleep(pause);
                }
                case 10 -> {
                    count("answers to the bank cut short");
                    gateway.stallAnswers();
                    Thread.sleep(pause);
                }
                case 11 -> {
                    count("bank's connections to Settle cut");
                    gateway.cut();
                }
                case 12 -> {
                    count("Settle unreachable for the bank");
                    gateway.takeDown();
                    Thread.sleep(pause);
                }
                default -> {
                    if (behave(bank, behaviour)) {
                        count("bank told to misbehave");
                    }
                }
            }
            bankLink.heal();
            gateway.heal();
            databaseLink.heal();
            if (!bank.isAlive()) {
                if (fault != 1) {
                    count("bank crashed by itself");
                }
                bank.start(Map.of());
            }
            for (JvmProcess dead : List.of(first, second)) {
                // Not always at once, so that one of them also has to carry on alone for a while.
                if (!dead.isAlive() && (dead == settle || random.nextInt(3) == 0)) {
                    if (dead.exitCode() == CrashingSettle.EXIT_CODE) {
                        count("Settle halted between two steps");
                    }
                    dead.start(crashPoint);
                }
            }
        }
    }

    private static Map<String, String> crashPoint(Random random) {
        var points = FaultPoints.Point.values();
        String point = points[random.nextInt(points.length)].name();
        String after = String.valueOf(1 + random.nextInt(30));
        return random.nextInt(4) == 0 ? Map.of() : Map.of("chaos.crash-at", point, "chaos.crash-after", after);
    }

    /**
     * Any mix of faults on the bank's network and process. Not {@code contradictReport}: a bank
     * that lies about its own books can make any ledger wrong, and Settle does not claim otherwise.
     */
    private static Map<String, Object> behaviour(Random random) {
        String[] instructionFaults = {"NONE", "LOSE", "WITHHOLD_ACK", "ARRIVE_LATE", "ARRIVE_LATE",
                "CRASH_BEFORE_PROCESSING", "CRASH_AFTER_PROCESSING"};
        Map<String, Object> behaviour = new HashMap<>();
        behaviour.put("instructionFault", instructionFaults[random.nextInt(instructionFaults.length)]);
        behaviour.put("holdMillis", 300 + random.nextInt(3_000));
        behaviour.put("processingMillis", random.nextInt(3) == 0 ? random.nextInt(1_500) : 0);
        behaviour.put("reportCopies", random.nextInt(4));
        behaviour.put("reorderReports", random.nextBoolean());
        behaviour.put("enquiriesUnavailable", random.nextInt(4) == 0);
        if (random.nextInt(6) == 0) {
            behaviour.put("rejectReason", "AM04");
        }
        return behaviour;
    }

    /** Stops the faults and waits until nothing is in flight. Returns how long that took. */
    private Duration recover(JdbcClient jdbc, Workload workload, List<JvmProcess> settles, JvmProcess bank,
                             FlakyLink databaseLink, FlakyLink bankLink, FlakyLink gateway) throws InterruptedException {
        long start = System.nanoTime();
        databaseLink.heal();
        bankLink.heal();
        gateway.heal();
        // Restarted without a crash point; whatever it was doing is interrupted once more.
        settles.forEach(settle -> {
            settle.kill();
            settle.start(Map.of());
        });
        if (!behave(bank, Map.of())) {
            bank.kill();
            bank.start(Map.of());
        }
        settles.forEach(settle -> assertThat(settle.awaitReady(Duration.ofSeconds(60))).as("Settle comes back").isTrue());
        assertThat(bank.awaitReady(Duration.ofSeconds(60))).as("the bank comes back").isTrue();
        workload.finish(QUIET);
        while (System.nanoTime() - start < QUIET.toNanos() && (unfinished(jdbc) > 0 || waitingAtTheBank(workload, bank) > 0)) {
            Thread.sleep(200);
        }
        return Duration.ofNanos(System.nanoTime() - start);
    }

    private static long waitingAtTheBank(Workload workload, JvmProcess bank) {
        return outcomesAtTheBank(workload, bank).values().stream().filter("SENT"::equals).count();
    }

    /** What the bank knows of every payment that it promised its customers to send, by message id. */
    private static Map<String, String> outcomesAtTheBank(Workload workload, JvmProcess bank) {
        RestClient http = RestClient.create(bank.url());
        Map<String, String> outcomes = new HashMap<>();
        workload.sent().forEach(sent -> outcomes.put(sent.messageId(), (String) http.get().uri("/payments/{id}", sent.messageId())
                .retrieve().body(Map.class).get("state")));
        return outcomes;
    }

    /** Payments and messages in flight, then cleared payments not settled, then those not on a statement yet, and differences without an explanation yet. */
    private static long unfinished(JdbcClient jdbc) {
        return inFlight(jdbc).size() + jdbc.sql("""
                        SELECT count(*) FROM payment p
                         WHERE p.state = 'CLEARED'
                            OR p.state = 'SETTLED' AND NOT EXISTS (SELECT 1 FROM participant_statement s
                                                                    WHERE s.cycle_id = p.settlement_cycle_id)
                        """).query(Long.class).single() + jdbc.sql("""
                        SELECT count(*) FROM incoming_payment p
                         WHERE p.state = 'CREDITED'
                            OR p.state = 'SETTLED' AND NOT EXISTS (SELECT 1 FROM participant_statement s
                                                                    WHERE s.cycle_id = p.settlement_cycle_id)
                        """).query(Long.class).single() + jdbc.sql("""
                        SELECT count(*) FROM reconciliation_item i WHERE i.result <> 'MATCHED'
                           AND NOT EXISTS (SELECT 1 FROM reconciliation_resolution r WHERE r.item_id = i.id)
                        """).query(Long.class).single();
    }

    /** V1 and V2. Cycles keep closing every few seconds, so V3 is given some time instead. */
    private static List<Violation> inFlight(JdbcClient jdbc) {
        return new InvariantChecker(jdbc).unfinishedFor(Duration.ZERO).stream()
                .filter(violation -> !violation.invariantId().equals("V3")).toList();
    }

    private static List<String> whatIsWrong(JdbcClient jdbc, Workload workload, List<Long> payers, JvmProcess bank) {
        List<String> wrong = new ArrayList<>(workload.problems());
        InvariantChecker checker = new InvariantChecker(jdbc);
        checker.check().stream().map(Violation::toString).forEach(wrong::add);
        inFlight(jdbc).stream().map(Violation::toString).forEach(wrong::add);
        checker.unfinishedFor(Duration.ofSeconds(10)).stream().map(Violation::toString).forEach(wrong::add);
        // This bank's statements are right, so every difference has to have been explained by a later match.
        jdbc.sql("""
                        SELECT 'open exception: ' || i.result || ' for payment ' || coalesce(i.payment_id::text, 'from the bank ' || i.incoming_payment_id, 'nobody knows') || ': ' || i.reason
                          FROM reconciliation_item i
                         WHERE i.result <> 'MATCHED'
                           AND NOT EXISTS (SELECT 1 FROM reconciliation_resolution r WHERE r.item_id = i.id)
                        """).query(String.class).list().forEach(wrong::add);

        List<Workload.Placed> placed = workload.placed();
        long recorded = jdbc.sql("SELECT count(*) FROM payment").query(Long.class).single();
        if (recorded != placed.size()) {
            wrong.add("P2 clients placed " + placed.size() + " payments, Settle recorded " + recorded);
        }

        Map<String, String> states = new HashMap<>();
        jdbc.sql("SELECT id::text, state FROM payment").query((rs, row) -> states.put(rs.getString(1), rs.getString(2))).list();
        Map<Long, Long> expected = new TreeMap<>();
        payers.forEach(payer -> expected.put(payer, OPENING_BALANCE));
        Map<String, Long> cleared = new TreeMap<>();
        BANK_ACCOUNTS.forEach(account -> cleared.put(account, 0L));
        for (Workload.Placed payment : placed) {
            switch (states.getOrDefault(payment.paymentId(), "missing")) {
                case "COMPLETED" -> {
                    expected.merge(payment.payer(), -payment.minorUnits(), Long::sum);
                    expected.merge(payment.payee(), payment.minorUnits(), Long::sum);
                }
                case "SETTLED" -> {
                    expected.merge(payment.payer(), -payment.minorUnits(), Long::sum);
                    cleared.merge(payment.bankAccount(), payment.minorUnits(), Long::sum);
                }
                case "REVERSED", "REJECTED" -> { }
                default -> wrong.add("client was told about " + payment + ", which is "
                        + states.getOrDefault(payment.paymentId(), "missing"));
            }
        }
        long received = 0;
        Map<String, String> here = new HashMap<>();
        jdbc.sql("SELECT message_id, state || coalesce(' ' || reason_code, '') FROM incoming_payment").query((rs, row) -> here.put(rs.getString(1), rs.getString(2))).list();
        Map<String, String> there = outcomesAtTheBank(workload, bank);
        Set<String> references = new HashSet<>();
        for (Workload.Sent sent : workload.sent()) {
            String outcome = there.get(sent.messageId());
            String agreed = switch (here.getOrDefault(sent.messageId(), "missing")) {
                case "SETTLED" -> "CREDITED";
                case "missing" -> "NOT_RECEIVED";
                // A copy can arrive after the bank was told that nothing had. It is too late, which is why that was true.
                case "REJECTED TM01" -> "NOT_RECEIVED".equals(outcome) ? outcome : "REJECTED";
                case "REJECTED AC01", "REJECTED AM05" -> "REJECTED";
                default -> "settled by now";
            };
            if (!agreed.equals(outcome)) {
                wrong.add("the bank says " + outcome + " about " + sent + ", Settle has " + here.get(sent.messageId()));
            }
            if ("CREDITED".equals(outcome)) {
                received += sent.minorUnits();
                expected.merge(sent.payee(), sent.minorUnits(), Long::sum);
                if (!references.add(sent.endToEndId())) {
                    wrong.add("the reference " + sent.endToEndId() + " was credited twice");
                }
            }
        }
        long taken = balanceAtTheBank(bank, DEBTOR);
        if (taken != -received) {
            wrong.add("the bank took " + -taken + " from its customers, " + received + " was credited here");
        }
        expected.forEach((payer, amount) -> {
            long actual = jdbc.sql("SELECT balance * normal_sign FROM account_balance WHERE account_id = ?")
                    .param(payer).query(Long.class).single();
            if (actual != amount) {
                wrong.add("account " + payer + " has " + actual + ", its payments add up to " + amount);
            }
        });
        long paidOut = jdbc.sql("""
                        SELECT -coalesce(sum(b.balance), 0)::bigint FROM account a JOIN account_balance b ON b.account_id = a.id
                         WHERE a.code = 'SETTLEMENT-ZAR'
                        """).query(Long.class).single();
        long owed = cleared.values().stream().mapToLong(Long::longValue).sum() - received;
        if (paidOut != owed) {
            wrong.add("Settle paid the bank " + paidOut + " in the end, the payments in both directions come to " + owed);
        }
        cleared.forEach((account, amount) -> {
            long credited = balanceAtTheBank(bank, account);
            if (credited != amount) {
                wrong.add("the bank credited " + credited + " to " + account + ", Settle settled " + amount);
            }
        });
        return wrong;
    }

    private static long balanceAtTheBank(JvmProcess bank, String account) {
        Map<?, ?> books = RestClient.create(bank.url()).get().uri("/accounts/{a}", account).retrieve().body(Map.class);
        return ((Number) books.get("balanceMinorUnits")).longValue();
    }

    private void report(long seed, JdbcClient jdbc, Workload workload, Duration recovery, List<String> wrong)
            throws IOException {
        Map<String, Long> states = new TreeMap<>();
        jdbc.sql("SELECT state, count(*) FROM payment GROUP BY state")
                .query((rs, row) -> states.put(rs.getString(1), rs.getLong(2))).list();
        Map<String, Long> incoming = new TreeMap<>();
        jdbc.sql("SELECT state || coalesce(' ' || reason_code, ''), count(*) FROM incoming_payment GROUP BY 1")
                .query((rs, row) -> incoming.put(rs.getString(1), rs.getLong(2))).list();
        long repeated = jdbc.sql("SELECT count(*) FROM outbox_event WHERE attempts > 1").query(Long.class).single();
        long dead = jdbc.sql("SELECT count(*) FROM outbox_event WHERE status = 'DEAD'").query(Long.class).single();
        long cycles = jdbc.sql("SELECT count(*) FROM settlement_cycle WHERE journal_entry_id IS NOT NULL").query(Long.class).single();
        long explained = jdbc.sql("SELECT count(*) FROM reconciliation_resolution").query(Long.class).single();
        Path summary = Path.of("target", "chaos", "summary.md");
        if (Files.notExists(summary)) {
            Files.writeString(summary, """
                    | Seed | Faults | Payments | From the bank | Client retries | Sent more than once | Dead letters | Cycles paid | Differences explained later | Finished after | Result |
                    |---|---|---|---|---|---|---|---|---|---|---|
                    """);
        }
        String row = "| %d | %s | %d: %s | %d: %s | %d | %d | %d | %d | %d | %.1f s | %s |%n".formatted(seed, faults,
                workload.placed().size(), states, workload.sent().size(), incoming, workload.retries(), repeated, dead, cycles, explained, recovery.toMillis() / 1000.0,
                wrong.isEmpty() ? "no violations" : wrong.size() + " problem(s)");
        Files.writeString(summary, row, StandardOpenOption.APPEND);
        System.out.print("ChaosTest " + row);
    }

    private void count(String fault) {
        faults.merge(fault, 1, Integer::sum);
    }

    private static boolean behave(JvmProcess bank, Map<String, Object> behaviour) {
        try {
            RestClient.create(bank.url()).put().uri("/admin/behaviour").contentType(MediaType.APPLICATION_JSON)
                    .body(behaviour).retrieve().toBodilessEntity();
            return true;
        } catch (RuntimeException e) {
            return false; // it just crashed
        }
    }

    private static JvmProcess bank(int port, int gatewayPort, Path directory) {
        return new JvmProcess(ParticipantSimulatorApplication.class, port, Map.of(
                // settle-core's application.yaml is on the same classpath.
                "spring.config.name", "simulator",
                "spring.autoconfigure.exclude", SimulatedBankProcess.NOT_FOR_THE_BANK,
                "sim.bank-code", BANK,
                "sim.settle-url", "http://localhost:" + gatewayPort,
                "sim.report-delay", "50ms",
                "sim.accounts", String.join(",", BANK_ACCOUNTS) + "," + DEBTOR,
                "sim.payment-lifetime", "4s",
                "sim.clock-skew-margin", "1s",
                "sim.request-timeout", "500ms",
                "sim.journal", directory.resolve("bank.jsonl").toString()), directory.resolve("bank.log"));
    }

    /** Short deadlines, so that a run passes through many of them. */
    private static JvmProcess settle(int port, FlakyLink database, FlakyLink bank, String databaseName, Path directory, String log) {
        Map<String, String> settings = new HashMap<>();
        settings.put("spring.datasource.url", "jdbc:postgresql://localhost:" + database.port() + "/" + databaseName
                + "?currentSchema=settle");
        settings.put("spring.datasource.hikari.connection-timeout", "2000");
        settings.put("settle.switch.participants[0].code", BANK);
        settings.put("settle.switch.participants[0].name", "Simulated bank");
        settings.put("settle.switch.participants[0].base-url", "http://localhost:" + bank.port());
        settings.put("settle.switch.request-timeout", "500ms");
        settings.put("settle.outbox.poll-interval", "100ms");
        settings.put("settle.outbox.claim-lease", "1s");
        settings.put("settle.outbox.first-retry-delay", "200ms");
        settings.put("settle.outbox.max-retry-delay", "1s");
        settings.put("settle.resolution.sweep-interval", "200ms");
        settings.put("settle.resolution.instruction-lifetime", "4s");
        settings.put("settle.resolution.clock-skew-margin", "1s");
        settings.put("settle.resolution.report-deadline", "2s");
        settings.put("settle.resolution.first-enquiry-delay", "300ms");
        settings.put("settle.resolution.max-enquiry-delay", "2s");
        settings.put("settle.settlement.cycle-length", "3s");
        settings.put("settle.settlement.poll-interval", "200ms");
        settings.put("settle.reconciliation.poll-interval", "200ms");
        return new JvmProcess(CrashingSettle.class, port, settings, directory.resolve(log));
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
