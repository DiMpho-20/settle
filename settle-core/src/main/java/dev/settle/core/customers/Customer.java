package dev.settle.core.customers;

import dev.settle.core.ledger.Account;
import java.time.Instant;
import java.util.UUID;

/** @param account its code is the number that other people pay to */
public record Customer(UUID id, String firstName, String email, Instant since, Account account) {

    @Override
    public String toString() {
        return "Customer " + id;
    }
}
