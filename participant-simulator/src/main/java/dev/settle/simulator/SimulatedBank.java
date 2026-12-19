package dev.settle.simulator;

import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.PaymentStatusReport;
import dev.settle.messages.StatusReason;
import dev.settle.messages.TransactionStatus;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/**
 * The simulated bank's state: its beneficiary accounts and the instructions it has processed.
 *
 * <p>State is in memory: a restart forgets everything. That is enough for a well-behaved
 * participant; failure behaviour (and persistence, if needed) arrives in Phase 5.
 */
@Component
public class SimulatedBank {

    private final String bankCode;
    private final Set<String> accounts = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicLong> balances = new ConcurrentHashMap<>();
    private final Map<String, PaymentStatusReport> processed = new ConcurrentHashMap<>();

    public SimulatedBank(SimulatorProperties properties) {
        this.bankCode = properties.bankCode();
        properties.accounts().forEach(this::openAccount);
    }

    public String bankCode() {
        return bankCode;
    }

    public void openAccount(String account) {
        accounts.add(account);
        balances.putIfAbsent(account, new AtomicLong());
    }

    /**
     * Processes an instruction at most once per message id. Returns the status report for it and
     * whether this call was the first to see it.
     */
    public Result receive(CreditTransferInstruction instruction) {
        boolean[] first = {false};
        PaymentStatusReport report = processed.computeIfAbsent(instruction.messageId(), id -> {
            first[0] = true;
            return decide(instruction);
        });
        return new Result(report, first[0]);
    }

    public Optional<PaymentStatusReport> statusOf(String messageId) {
        return Optional.ofNullable(processed.get(messageId));
    }

    public Optional<Long> balanceOf(String account) {
        return Optional.ofNullable(balances.get(account)).map(AtomicLong::get);
    }

    private PaymentStatusReport decide(CreditTransferInstruction instruction) {
        if (!accounts.contains(instruction.creditorAccount())) {
            return report(instruction, TransactionStatus.RJCT, StatusReason.INCORRECT_ACCOUNT_NUMBER,
                    "no account " + instruction.creditorAccount() + " at " + bankCode);
        }
        if (!"ZAR".equals(instruction.currency())) {
            return report(instruction, TransactionStatus.RJCT, StatusReason.NARRATIVE, "only ZAR is supported");
        }
        long minorUnits = new BigDecimal(instruction.amount()).movePointRight(2).longValueExact();
        balances.get(instruction.creditorAccount()).addAndGet(minorUnits);
        return report(instruction, TransactionStatus.ACSC, null, null);
    }

    private PaymentStatusReport report(CreditTransferInstruction instruction, TransactionStatus status,
                                       String reason, String info) {
        return new PaymentStatusReport("RPT-" + UUID.randomUUID(), Instant.now(), instruction.messageId(),
                instruction.endToEndId(), status, reason, info);
    }

    public record Result(PaymentStatusReport report, boolean firstDelivery) {}
}
