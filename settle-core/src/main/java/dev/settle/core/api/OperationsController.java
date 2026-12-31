package dev.settle.core.api;

import static dev.settle.core.api.Requests.justification;

import dev.settle.core.payments.OperatorAction;
import dev.settle.core.payments.PaymentRepairs;
import dev.settle.core.payments.PaymentRepairs.Resolution;
import dev.settle.core.payments.UnresolvedPayment;
import dev.settle.core.payments.UnresolvedPayments;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * For operators: what is stuck, what was given up on, what other banks contradict, and the few
 * actions that are safe to take about it. Contract: docs/design/outbox.md.
 */
@RestController
@RequestMapping("/ops")
class OperationsController {

    static final int MAX_ROWS = 100;
    static final long MAX_AGE_SECONDS = Duration.ofDays(36_500).toSeconds();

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

    record DeadLetter(long eventId, UUID paymentId, String paymentState, int attempts, String error, Instant createdAt,
                      Instant diedAt) {

        static DeadLetter from(PaymentRepairs.DeadLetter letter) {
            var event = letter.event();
            return new DeadLetter(event.id(), event.paymentId(), letter.paymentState().name(), event.attempts(),
                    event.lastError(), event.createdAt(), event.finishedAt());
        }
    }

    record ConflictingReport(long reportId, String kind, String messageId, UUID paymentId, String bankCode, String reportedStatus, String detail,
                             Instant receivedAt, String reviewedBy, String review) {

        static ConflictingReport from(PaymentRepairs.ReportConflict conflict) {
            var report = conflict.report();
            var review = conflict.review();
            return new ConflictingReport(report.id(), report.kind().name(), report.messageId(), report.paymentId(), report.participantCode(),
                    report.reportedStatus(), report.detail(), report.receivedAt(),
                    review == null ? null : review.operator(), review == null ? null : review.reason());
        }
    }

    /** {@code operator} is needed only while Settle asks for no login. */
    record ActionRequest(String operator, String reason) {}

    record ResolutionRequest(Resolution outcome, String operator, String reason) {}

    record Queued(long eventId, String status) {}

    private final UnresolvedPayments unresolved;
    private final PaymentRepairs repairs;

    OperationsController(UnresolvedPayments unresolved, PaymentRepairs repairs) {
        this.unresolved = unresolved;
        this.repairs = repairs;
    }

    /** In-flight payments at least {@code olderThanSeconds} old, oldest first (at most 100). */
    @GetMapping("/unresolved-payments")
    List<Unresolved> unresolvedPayments(@RequestParam(defaultValue = "60") long olderThanSeconds) {
        if (olderThanSeconds < 0 || olderThanSeconds > MAX_AGE_SECONDS) {
            throw new BadRequestException("olderThanSeconds must be between 0 and " + MAX_AGE_SECONDS);
        }
        return unresolved.olderThan(Duration.ofSeconds(olderThanSeconds), MAX_ROWS).stream().map(Unresolved::from).toList();
    }

    /** Instructions Settle stopped trying to deliver, newest first (at most 100). */
    @GetMapping("/dead-letters")
    List<DeadLetter> deadLetters() {
        return repairs.deadLetters(MAX_ROWS).stream().map(DeadLetter::from).toList();
    }

    /** Queues a dead letter again. 409 if that could not help or would not be safe. */
    @PostMapping("/dead-letters/{eventId}/retry")
    Queued retry(@PathVariable long eventId, @RequestBody ActionRequest request, Principal login) {
        return repairs.retryDelivery(eventId, justification(login, request.operator(), request.reason()))
                .map(event -> new Queued(event.id(), event.status().name()))
                .orElseThrow(() -> new NotFoundException("no outbox event " + eventId));
    }

    /** Ends an UNKNOWN payment on the operator's word. 409 while its instruction could still arrive. */
    @PostMapping("/payments/{id}/resolution")
    PaymentResponse resolve(@PathVariable UUID id, @RequestBody ResolutionRequest request, Principal login) {
        if (request.outcome() == null) {
            throw new BadRequestException("outcome must be CLEARED or REVERSED");
        }
        return repairs.resolve(id, request.outcome(), justification(login, request.operator(), request.reason()))
                .map(PaymentResponse::from)
                .orElseThrow(() -> new NotFoundException("No payment " + id));
    }

    @GetMapping("/payments/{id}/actions")
    List<OperatorAction> actions(@PathVariable UUID id) {
        return repairs.actionsOn(id);
    }

    /** Status reports that cannot be right as they are, newest first (at most 100). */
    @GetMapping("/conflicting-reports")
    List<ConflictingReport> conflictingReports() {
        return repairs.conflicts(MAX_ROWS).stream().map(ConflictingReport::from).toList();
    }

    /**
     * Records that someone has dealt with a conflicting report. Moves no money. {@code reportId} is
     * needed only if several reports have the same message id; 409 says so.
     */
    @PostMapping("/conflicting-reports/{messageId}/review")
    OperatorAction review(@PathVariable String messageId, @RequestParam(required = false) Long reportId, @RequestBody ActionRequest request, Principal login) {
        return repairs.reviewConflict(messageId, reportId, justification(login, request.operator(), request.reason()))
                .orElseThrow(() -> new NotFoundException("no conflicting report " + messageId));
    }
}
