package dev.settle.core.concurrency;

import dev.settle.core.concurrency.ReadModifyWriteTransfer.Strategy;
import dev.settle.core.db.TransactionRunner;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.invariants.Violation;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.AccountType;
import dev.settle.core.ledger.JournalEntryRequest;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.support.IsolatedDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Compares concurrency-control strategies for ledger transfers on correctness and throughput.
 * Excluded from the normal build; run with:
 *
 * <pre>./mvnw -pl settle-core test -Pbenchmark</pre>
 *
 * Results are written to {@code settle-core/target/concurrency-benchmark.md}.
 */
@Tag("benchmark")
class ConcurrencyStrategyBenchmarkTest {

    static final Currency ZAR = Currency.getInstance("ZAR");
    static final int THREADS = 32;
    static final int TRANSFERS_PER_THREAD = 25;
    static final int ROUNDS = 3;

    record Result(String strategy, String workload, int round, int succeeded, int failed, long retries,
                  double perSecond, List<Violation> violations) {}

    @Test
    void compareStrategies() throws Exception {
        List<Result> results = new ArrayList<>();
        for (int round = 1; round <= ROUNDS; round++) {
            for (String workload : List.of("hot", "spread")) {
                results.add(run("Locks: READ COMMITTED + FOR UPDATE (Settle)", workload, round, null));
                for (Strategy strategy : Strategy.values()) {
                    results.add(run(strategy.name(), workload, round, strategy));
                }
            }
        }
        String report = render(results);
        System.out.println(report);
        Files.writeString(Path.of("target/concurrency-benchmark.md"), report);
    }

    private Result run(String name, String workload, int round, Strategy strategy) throws Exception {
        try (IsolatedDatabase db = IsolatedDatabase.create(THREADS + 2)) {
            Ledger ledger = Ledger.forDataSource(db.dataSource());
            Account funding = ledger.openAccount("FUNDING", "funding", AccountType.EQUITY, ZAR);
            List<Account> accounts = new ArrayList<>();
            for (int i = 0; i < THREADS * 2; i++) {
                Account account = ledger.openAccount("C" + i, "c", AccountType.LIABILITY, ZAR);
                ledger.post(JournalEntryRequest.builder("DEPOSIT", ZAR)
                        .debit(funding.id(), 10_000_000).credit(account.id(), 10_000_000).build());
                accounts.add(account);
            }

            TransferService service;
            TransactionRunner runner;
            if (strategy == null) {
                service = new LedgerTransferService(ledger, ZAR);
                runner = null;
            } else {
                db.leaveBalancesToTheCaller();
                ReadModifyWriteTransfer rmw = new ReadModifyWriteTransfer(db.dataSource(), strategy);
                service = rmw;
                runner = rmw.runner();
            }

            // hot: every thread pays out of account 0 to its own payee.
            // spread: every thread uses its own disjoint pair of accounts (no contention).
            var outcome = ConcurrentRunner.run(THREADS, i -> {
                Account from = workload.equals("hot") ? accounts.get(0) : accounts.get(2 * i);
                Account to = accounts.get(2 * i + 1);
                for (int n = 0; n < TRANSFERS_PER_THREAD; n++) {
                    try {
                        service.transfer(from.id(), to.id(), 1);
                    } catch (RuntimeException e) {
                        throw new CountedFailure(n, e);
                    }
                }
            });

            int attempted = THREADS * TRANSFERS_PER_THREAD;
            int failed = outcome.failures().stream()
                    .mapToInt(f -> f instanceof CountedFailure c ? TRANSFERS_PER_THREAD - c.completed : TRANSFERS_PER_THREAD)
                    .sum();
            int succeeded = attempted - failed;
            double seconds = outcome.elapsedNanos() / 1e9;
            List<Violation> violations = new InvariantChecker(db.jdbc()).check();
            return new Result(name, workload, round, succeeded, failed,
                    runner == null ? 0 : runner.retryCount(), succeeded / seconds, violations);
        }
    }

    /** Remembers how many transfers a thread completed before giving up. */
    static final class CountedFailure extends RuntimeException {
        final int completed;

        CountedFailure(int completed, RuntimeException cause) {
            super(cause);
            this.completed = completed;
        }
    }

    private static String render(List<Result> results) {
        StringBuilder out = new StringBuilder();
        out.append("| Strategy | Workload | Round | Succeeded | Gave up | Retries | Transfers/s | Invariant violations |\n");
        out.append("|---|---|---|---|---|---|---|---|\n");
        for (Result r : results) {
            String violations = r.violations().isEmpty() ? "none"
                    : r.violations().stream().map(Violation::invariantId).distinct().collect(Collectors.joining(", "))
                            + " (" + r.violations().size() + ")";
            out.append("| %s | %s | %d | %d | %d | %d | %.0f | %s |\n".formatted(
                    r.strategy(), r.workload(), r.round(), r.succeeded(), r.failed(), r.retries(), r.perSecond(), violations));
        }
        out.append("\n%d threads x %d transfers per run; JDK %s; %d CPUs.\n".formatted(
                THREADS, TRANSFERS_PER_THREAD, Runtime.version(), Runtime.getRuntime().availableProcessors()));
        return out.toString();
    }
}
