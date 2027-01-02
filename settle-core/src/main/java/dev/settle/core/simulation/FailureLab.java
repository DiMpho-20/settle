package dev.settle.core.simulation;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.invariants.Violation;
import dev.settle.core.ledger.Account;
import dev.settle.core.ledger.Ledger;
import dev.settle.core.ledger.Money;
import dev.settle.core.payments.AccountGate;
import dev.settle.core.payments.Beneficiary;
import dev.settle.core.payments.InTransitGate;
import dev.settle.core.payments.Payment;
import dev.settle.core.payments.PaymentService;
import dev.settle.core.payments.ResolutionProperties;
import dev.settle.core.payments.SubmitPayment;
import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.SwitchProperties;
import java.time.Duration;
import java.util.Arrays;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/**
 * Runs one payment through one failure. The payment is an ordinary one, and only its instruction is
 * treated badly by the bank, so runs of several people do not disturb each other or other payments.
 *
 * <p>A run keeps nothing in memory: everything about it is the payment. So it does not matter whether
 * the page that started it is still open, or which instance is asked about it.
 */
@Service
public class FailureLab {

    /** Marks the payments of the lab, whose books anyone who may use the lab can see. */
    private static final String REFERENCE = "Failure lab ";
    private static final String ACCOUNT = "B-200";
    private static final Money AMOUNT = Money.of(250_00, Currency.getInstance("ZAR"));

    /** Long enough for a few attempts, and short enough to watch. */
    private static final Duration LIFETIME = Duration.ofSeconds(20);
    private static final Duration RESTART = Duration.ofMinutes(2);
    /** Settle tries about three times in vain. */
    private static final Duration OUTAGE = Duration.ofSeconds(5);

    /**
     * @param available whether it can end as described with this bank
     * @param unavailableBecause null if it is available
     * @param expectedSeconds how long a run usually takes
     * @param givesUpAfterSeconds how long it takes at most, unless the bank stays away
     */
    public record Option(Scenario scenario, boolean available, String unavailableBecause, long expectedSeconds, long givesUpAfterSeconds) {}

    /**
     * @param keepsBooks whether the bank still knows its payments after a restart; null if it does not answer
     * @param instructionLifetimeSeconds how long the bank may accept the instruction of a run
     */
    public record Plan(String bank, Boolean keepsBooks, String account, String amount, long instructionLifetimeSeconds, List<Option> scenarios) {}

    public record Run(UUID paymentId, Scenario scenario, long expectedSeconds, long givesUpAfterSeconds) {}

    /**
     * Both sides' books after a run.
     *
     * @param timesPaid how often the bank credited the payment
     * @param payerStarted what the payer had before it
     */
    public record Books(long timesPaid, String payerStarted, String payerHas, List<Violation> violations) {}

    private final SimulatedBanks banks;
    private final SyntheticMoney money;
    private final PaymentService payments;
    private final AccountGate accounts;
    private final InTransitGate gate;
    private final Ledger ledger;
    private final InvariantChecker invariants;
    private final ResolutionProperties resolution;
    private final SwitchProperties network;

    FailureLab(SimulatedBanks banks, SyntheticMoney money, PaymentService payments, AccountGate accounts, InTransitGate gate,
               Ledger ledger, InvariantChecker invariants, ResolutionProperties resolution, SwitchProperties network) {
        this.banks = banks;
        this.money = money;
        this.payments = payments;
        this.accounts = accounts;
        this.gate = gate;
        this.ledger = ledger;
        this.invariants = invariants;
        this.resolution = resolution;
        this.network = network;
    }

    /** What can be run with this bank, and how long it takes with the settings of this installation. */
    public Plan plan(Participant bank, boolean mayStopTheBank) {
        Boolean keepsBooks;
        try {
            keepsBooks = banks.about(bank).keepsBooks();
        } catch (BankUnavailableException e) {
            keepsBooks = null;
        }
        Boolean books = keepsBooks;
        return new Plan(bank.code(), keepsBooks, ACCOUNT, AMOUNT.toMajorUnits().toPlainString(), lifetime().toSeconds(),
                Arrays.stream(Scenario.values()).filter(scenario -> scenario != Scenario.NORMAL).map(scenario -> {
                    Optional<String> problem = scenario == Scenario.CRASH_BANK ? noCrash(bank, books, mayStopTheBank) : Optional.empty();
                    return new Option(scenario, problem.isEmpty(), problem.orElse(null), expected(scenario).toSeconds(), givesUpAfter(scenario).toSeconds());
                }).toList());
    }

    /** @throws IllegalArgumentException if the plan says that the scenario is not available */
    public Run start(Participant bank, Scenario scenario, boolean mayStopTheBank) {
        if (scenario == Scenario.CRASH_BANK) {
            noCrash(bank, banks.about(bank).keepsBooks(), mayStopTheBank).ifPresent(reason -> {
                throw new IllegalArgumentException(reason);
            });
        }
        String reference = REFERENCE + UUID.randomUUID().toString().substring(0, 8);
        banks.behave(bank, reference, behaviour(scenario, lifetime()));
        Account payer = money.openCustomer("Thandi", AMOUNT.currency(), Money.of(0, AMOUNT.currency()));
        accounts.enterDeposit(payer.id(), () -> {
            money.deposit(payer, AMOUNT);
            return null;
        });
        SubmitPayment command = SubmitPayment.offUs(payer.id(), new Beneficiary(bank.code(), ACCOUNT, "Lab"), AMOUNT, reference)
                .withInstructionLifetime(lifetime());
        Payment payment = accounts.enter(payer.id(), null, () -> gate.enter(() -> payments.submit(command)));
        return new Run(payment.id(), scenario, expected(scenario).toSeconds(), givesUpAfter(scenario).toSeconds());
    }

    /** Empty if there is no such payment or if it was not made by the lab. */
    public Optional<Books> books(UUID paymentId, Function<String, Optional<Participant>> bankOf) {
        return payments.find(paymentId)
                .filter(payment -> payment.isOffUs() && payment.reference() != null && payment.reference().startsWith(REFERENCE))
                .map(payment -> new Books(
                        banks.timesCredited(bankOf.apply(payment.beneficiary().bankCode()).orElseThrow(), paymentId.toString()),
                        payment.amount().toMajorUnits().toPlainString(),
                        ledger.balance(payment.payer()).holderAmount().toMajorUnits().toPlainString(),
                        invariants.check(payment.id())));
    }

    private static Optional<String> noCrash(Participant bank, Boolean keepsBooks, boolean mayStopTheBank) {
        if (!mayStopTheBank) {
            return Optional.of("Only an operator can stop a bank, because everyone's payments to it would wait.");
        }
        if (keepsBooks == null) {
            return Optional.of(bank.code() + " does not answer, so it is not known whether it keeps its books.");
        }
        return keepsBooks ? Optional.empty() : Optional.of(bank.code() + " keeps its books in memory here. After a crash it would have forgotten "
                + "that it paid, and say that the payment never came. Start it with SIM_JOURNAL to run this.");
    }

    private Duration lifetime() {
        Duration configured = resolution.instructionLifetime();
        return configured.compareTo(LIFETIME) < 0 ? configured : LIFETIME;
    }

    /** From here on, "never received" is proof. */
    private Duration conclusive() {
        return lifetime().plus(resolution.clockSkewMargin());
    }

    private Duration expected(Scenario scenario) {
        return switch (scenario) {
            case LOSE_INSTRUCTION, DELIVER_LATE -> conclusive().plus(resolution.sweepInterval());
            case CRASH_BANK -> Duration.ofMinutes(1);
            case BANK_DOWN -> outage(lifetime()).plusSeconds(4); // the pauses between attempts get longer
            default -> network.requestTimeout().plus(resolution.sweepInterval());
        };
    }

    /** One missed enquiry after the deciding moment, with its longest pause, is still within it. */
    private Duration givesUpAfter(Scenario scenario) {
        Duration longest = conclusive().plus(resolution.maxEnquiryDelay()).plus(network.requestTimeout().multipliedBy(2)).plusSeconds(10);
        return scenario == Scenario.CRASH_BANK ? longest.plus(RESTART) : longest;
    }

    /** Over well before the instruction expires, so that a later attempt still gets through. */
    private static Duration outage(Duration instructionLifetime) {
        Duration third = instructionLifetime.dividedBy(3);
        return third.compareTo(OUTAGE) < 0 ? third : OUTAGE;
    }

    /** The simulator's settings for a scenario. See docs/design/failure-handling.md. */
    public static Map<String, Object> behaviour(Scenario scenario, Duration instructionLifetime) {
        return switch (scenario) {
            case NORMAL -> throw new IllegalArgumentException("not a failure");
            case LOSE_ANSWER -> Map.of("instructionFault", "WITHHOLD_ACK", "reportCopies", 0);
            // Held for longer than Settle needs to find out, so the payment ends while the answer is still open.
            case STALL_ANSWER -> Map.of("instructionFault", "STALL_ANSWER", "holdMillis", 30_000, "reportCopies", 0);
            case LOSE_INSTRUCTION -> Map.of("instructionFault", "LOSE");
            case DELIVER_LATE -> Map.of("instructionFault", "ARRIVE_LATE", "holdMillis", instructionLifetime.plusSeconds(2).toMillis());
            case BANK_DOWN -> Map.of("instructionFault", "UNAVAILABLE", "recoverAfterMillis", outage(instructionLifetime).toMillis());
            case CRASH_BANK -> Map.of("instructionFault", "CRASH_AFTER_PROCESSING");
            case ANSWER_TWICE -> Map.of("reportCopies", 2);
            case CONTRADICT -> Map.of("contradictReport", true);
        };
    }
}
