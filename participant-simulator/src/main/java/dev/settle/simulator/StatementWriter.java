package dev.settle.simulator;

import dev.settle.messages.BankStatement;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Writes statements from the bank's books, with the fault the current {@link Behaviour} asks for. */
@Component
class StatementWriter {

    private static final String CURRENCY = "ZAR";

    private final SimulatedBank bank;
    private final SimulatorSettings settings;

    StatementWriter(SimulatedBank bank, SimulatorSettings settings) {
        this.bank = bank;
        this.settings = settings;
    }

    /** Empty while the period is not over. */
    Optional<BankStatement> write(String currency, Instant from, Instant to) {
        return bank.bookedBetween(from, to).map(booked -> {
            List<BankStatement.Entry> entries = CURRENCY.equals(currency)
                    ? distort(booked, settings.behaviour().statementFault(), from) : List.of();
            BigDecimal sum = entries.stream().map(entry -> new BigDecimal(entry.amount()))
                    .reduce(BigDecimal.ZERO.setScale(2), BigDecimal::add);
            return new BankStatement("STM-" + bank.bankCode() + "-" + currency + "-" + to, Instant.now(), bank.bankCode(),
                    currency, from, to, entries.size(), sum.toPlainString(), entries);
        });
    }

    private static List<BankStatement.Entry> distort(List<BankStatement.Entry> booked, Behaviour.StatementFault fault,
                                                     Instant from) {
        List<BankStatement.Entry> entries = new ArrayList<>(booked);
        if (fault == Behaviour.StatementFault.INVENT_LINE) {
            entries.add(new BankStatement.Entry("INVENTED", UUID.randomUUID().toString(), null, "1.00", "B-100", from));
            return entries;
        }
        if (entries.isEmpty()) {
            return entries;
        }
        BankStatement.Entry first = entries.getFirst();
        switch (fault) {
            case OMIT_LINE -> entries.removeFirst();
            case REPEAT_LINE -> entries.add(first);
            case WRONG_AMOUNT -> entries.set(0, with(first,
                    new BigDecimal(first.amount()).add(new BigDecimal("0.01")).toPlainString(), first.creditorAccount()));
            case WRONG_ACCOUNT -> entries.set(0, with(first, first.amount(), "NOT-" + first.creditorAccount()));
            default -> { }
        }
        return entries;
    }

    private static BankStatement.Entry with(BankStatement.Entry entry, String amount, String account) {
        return new BankStatement.Entry(entry.entryReference(), entry.originalMessageId(), entry.originalEndToEndId(),
                amount, account, entry.bookingDateTime(), entry.creditDebitIndicator());
    }
}
