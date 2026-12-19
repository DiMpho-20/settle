package dev.settle.core.concurrency;

import dev.settle.core.ledger.AccountId;

/** The operation under test: move money between two accounts. */
interface TransferService {

    void transfer(AccountId from, AccountId to, long minorUnits);
}
