package dev.settle.core.ledger;

import java.util.Currency;

public record Account(AccountId id, String code, String name, AccountType type, Currency currency) {}
