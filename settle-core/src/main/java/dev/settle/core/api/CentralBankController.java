package dev.settle.core.api;

import dev.settle.core.centralbank.SimulatedCentralBank;
import dev.settle.core.centralbank.SimulatedCentralBank.Scenario;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The simulated central bank: its books, and how it behaves. What it does to a cycle is in {@link SettlementController}. */
@RestController
@RequestMapping("/sim/central-bank")
@ConditionalOnProperty(name = "settle.simulation.endpoints-enabled", havingValue = "true", matchIfMissing = true)
class CentralBankController {

    static final int MOST_REQUESTS = 100;

    /** @param moved what all settlements together have added to the bank's account at the central bank */
    record Holding(String bankCode, String currency, String moved, long settlements) {}

    /** @param requests how many more requests meet the scenario; 0 if it behaves as usual */
    record State(Scenario scenario, int requests, List<Holding> holdings) {}

    /** @param requests how many requests in a row fail like this; 1 if left out */
    record BehaviourRequest(Scenario scenario, Integer requests) {}

    private final SimulatedCentralBank centralBank;

    CentralBankController(SimulatedCentralBank centralBank) {
        this.centralBank = centralBank;
    }

    @GetMapping
    State state() {
        var behaviour = centralBank.behaviour();
        return new State(behaviour.scenario(), behaviour.requests(), centralBank.holdings().stream()
                .map(h -> new Holding(h.bankCode(), h.currency().getCurrencyCode(),
                        BigDecimal.valueOf(h.moved(), h.currency().getDefaultFractionDigits()).toPlainString(), h.settlements())).toList());
    }

    /** Makes the next requests of Settle fail in a given way. NORMAL ends that at once. */
    @PutMapping("/behaviour")
    State behave(@RequestBody BehaviourRequest request) {
        if (request.scenario() == null) {
            throw new BadRequestException("scenario is required");
        }
        int requests = request.requests() == null ? 1 : request.requests();
        if (requests < 1 || requests > MOST_REQUESTS) {
            throw new BadRequestException("requests must be between 1 and " + MOST_REQUESTS);
        }
        centralBank.behave(request.scenario(), requests);
        return state();
    }
}
