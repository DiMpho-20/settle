package dev.settle.core.api;

import dev.settle.core.paymentswitch.Participant;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.security.Guests;
import dev.settle.core.simulation.FailureLab;
import dev.settle.core.simulation.Scenario;
import java.security.Principal;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The failure lab: one payment of its own for each run, with a failure that only that payment meets. */
@RestController
@RequestMapping("/sim/lab")
@ConditionalOnProperty(name = "settle.simulation.endpoints-enabled", havingValue = "true", matchIfMissing = true)
class LabController {

    record RunRequest(String bank, Scenario scenario) {}

    private final FailureLab lab;
    private final ParticipantRegistry participants;

    LabController(FailureLab lab, ParticipantRegistry participants) {
        this.lab = lab;
        this.participants = participants;
    }

    @GetMapping
    FailureLab.Plan plan(@RequestParam String bank, Principal caller) {
        return lab.plan(bank(bank), !Guests.isGuest(caller));
    }

    @PostMapping("/runs")
    ResponseEntity<FailureLab.Run> run(@RequestBody RunRequest request, Principal caller) {
        if (request.bank() == null || request.scenario() == null || request.scenario() == Scenario.NORMAL) {
            throw new BadRequestException("bank and a scenario other than NORMAL are required");
        }
        try {
            return ResponseEntity.accepted().body(lab.start(bank(request.bank()), request.scenario(), !Guests.isGuest(caller)));
        } catch (IllegalArgumentException e) {
            throw new ScenarioUnavailableException(e.getMessage());
        }
    }

    @GetMapping("/runs/{paymentId}/books")
    FailureLab.Books books(@PathVariable UUID paymentId) {
        return lab.books(paymentId, participants::find).orElseThrow(() -> new NotFoundException("No run with payment " + paymentId));
    }

    private Participant bank(String code) {
        return participants.find(code).orElseThrow(() -> new NotFoundException("No bank " + code));
    }
}
