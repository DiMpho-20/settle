package dev.settle.core.api;

import dev.settle.core.console.Desk;
import dev.settle.core.console.LedgerEntry;
import dev.settle.core.console.OperatorConsole;
import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.invariants.Violation;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the operator console reads. Its actions are in {@link OperationsController}. */
@RestController
@RequestMapping("/ops")
class ConsoleController {

    record Invariants(List<Violation> violations) {}

    private final OperatorConsole console;
    private final InvariantChecker invariants;

    ConsoleController(OperatorConsole console, InvariantChecker invariants) {
        this.console = console;
        this.invariants = invariants;
    }

    @GetMapping("/desk")
    Desk desk() {
        return console.desk();
    }

    @GetMapping("/payments/{id}/history")
    OperatorConsole.History history(@PathVariable UUID id) {
        return console.history(id).orElseThrow(() -> new NotFoundException("No payment " + id));
    }

    /** One journal entry with its accounts, for example the one that settled a cycle. */
    @GetMapping("/ledger-entries/{id}")
    LedgerEntry ledgerEntry(@PathVariable long id) {
        return console.ledgerEntry(id).orElseThrow(() -> new NotFoundException("no ledger entry " + id));
    }

    /** Checks the whole database now. It reads every table, so it is meant for a simulator's data. */
    @GetMapping("/invariants")
    Invariants invariants() {
        return new Invariants(invariants.check());
    }
}
