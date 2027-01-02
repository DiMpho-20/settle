package dev.settle.core.api;

import dev.settle.core.console.BankActivity;
import dev.settle.core.console.BankMessage;
import dev.settle.core.console.Overview;
import dev.settle.core.console.OverviewConsole;
import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.simulation.BankUnavailableException;
import dev.settle.core.simulation.SimulatedBanks;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClientException;

/** Settle and the banks at a glance. Numbers, states and times only, so that guests see the same as an operator. */
@RestController
@RequestMapping("/ops")
class OverviewController {

    private static final Duration ASK_AGAIN_AFTER = Duration.ofSeconds(1);

    /**
     * @param reachable whether the bank answers now
     * @param answerMs how long it took; null if it did not answer
     * @param about what it says about itself; null if it did not answer
     */
    record Health(boolean reachable, Long answerMs, SimulatedBanks.About about) {}

    /** @param activity in the last 24 hours */
    record Bank(String code, String name, Health health, BankActivity activity) {}

    private static final BankActivity NOTHING = new BankActivity(Map.of(), Map.of(), List.of());

    private final OverviewConsole console;
    private final ParticipantRegistry participants;
    private final SimulatedBanks banks;

    private Map<String, Health> known;
    private long askedAt;

    OverviewController(OverviewConsole console, ParticipantRegistry participants, SimulatedBanks banks) {
        this.console = console;
        this.participants = participants;
        this.banks = banks;
    }

    @GetMapping("/overview")
    Overview overview() {
        return console.overview();
    }

    @GetMapping("/banks")
    List<Bank> banks() {
        List<Participant> all = participants.all();
        Map<String, Health> health = health(all);
        Map<String, BankActivity> activity = console.activity();
        return all.stream().map(bank -> new Bank(bank.code(), bank.name(), health.get(bank.code()), activity.getOrDefault(bank.code(), NOTHING))).toList();
    }

    /** The latest messages between Settle and a bank, newest first. */
    @GetMapping("/banks/{code}/messages")
    List<BankMessage> messages(@PathVariable String code) {
        Participant bank = participants.find(code).orElseThrow(() -> new NotFoundException("No bank " + code));
        return console.messages(bank.code());
    }

    /**
     * Asks all banks at the same time, because one that is away takes seconds to say nothing. Everybody who
     * looks within a second gets the same answer, so that the page cannot be used to flood a bank.
     */
    private synchronized Map<String, Health> health(List<Participant> all) {
        boolean fresh = known != null && System.nanoTime() - askedAt < ASK_AGAIN_AFTER.toNanos();
        if (!fresh || !all.stream().allMatch(bank -> known.containsKey(bank.code()))) {
            Map<String, Future<Health>> asked;
            try (ExecutorService each = Executors.newVirtualThreadPerTaskExecutor()) {
                asked = all.stream().collect(Collectors.toMap(Participant::code, bank -> each.submit(() -> ask(bank))));
            } // waits for all of them
            known = asked.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, answer -> answer.getValue().resultNow()));
            askedAt = System.nanoTime();
        }
        return known;
    }

    private Health ask(Participant bank) {
        long start = System.nanoTime();
        try {
            SimulatedBanks.About about = banks.about(bank);
            return new Health(true, Duration.ofNanos(System.nanoTime() - start).toMillis(), about);
        } catch (BankUnavailableException | RestClientException e) {
            return new Health(false, null, null);
        }
    }
}
