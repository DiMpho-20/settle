package dev.settle.core.api;

import dev.settle.core.payments.UnresolvedPayment;
import dev.settle.core.payments.UnresolvedPayments;
import dev.settle.core.paymentswitch.InboundMessageLog;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read-only views for operators: what is stuck, and what other banks contradict. */
@RestController
@RequestMapping("/ops")
class OperationsController {

    static final int MAX_ROWS = 100;

    record Unresolved(UUID paymentId, String state, String bankCode, String amount, String currency, Instant createdAt,
                      long ageSeconds, String delivery, String lastEnquiry, int enquiries, Instant nextCheckAt,
                      String explanation) {

        static Unresolved from(UnresolvedPayment unresolved) {
            var payment = unresolved.payment();
            return new Unresolved(payment.id(), payment.state().name(), payment.beneficiary().bankCode(),
                    payment.amount().toMajorUnits().toPlainString(), payment.amount().currency().getCurrencyCode(),
                    payment.createdAt(), unresolved.age().toSeconds(),
                    unresolved.delivery() == null ? null : unresolved.delivery().name(),
                    unresolved.lastEnquiry() == null ? null : unresolved.lastEnquiry().name(),
                    payment.enquiryCount(), unresolved.nextCheckAt(), unresolved.explanation());
        }
    }

    private final UnresolvedPayments unresolved;
    private final InboundMessageLog inbound;

    OperationsController(UnresolvedPayments unresolved, InboundMessageLog inbound) {
        this.unresolved = unresolved;
        this.inbound = inbound;
    }

    /** In-flight payments at least {@code olderThanSeconds} old, oldest first (at most 100). */
    @GetMapping("/unresolved-payments")
    List<Unresolved> unresolvedPayments(@RequestParam(defaultValue = "60") long olderThanSeconds) {
        if (olderThanSeconds < 0) {
            throw new BadRequestException("olderThanSeconds cannot be negative");
        }
        return unresolved.olderThan(Duration.ofSeconds(olderThanSeconds), MAX_ROWS).stream().map(Unresolved::from).toList();
    }

    /** Status reports that contradicted a payment's final outcome, newest first (at most 100). */
    @GetMapping("/conflicting-reports")
    List<InboundMessageLog.Conflict> conflictingReports() {
        return inbound.conflicts(MAX_ROWS);
    }
}
