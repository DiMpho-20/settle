package dev.settle.core.api;

import dev.settle.core.console.Desk;
import dev.settle.core.console.IncomingConsole;
import dev.settle.core.console.LedgerEntry;
import dev.settle.core.console.OperatorConsole;
import dev.settle.core.console.PaymentBrowser;
import dev.settle.core.console.PaymentEvent;
import dev.settle.core.console.PaymentSummary;
import dev.settle.core.incoming.ReturnIncoming;
import dev.settle.core.reconciliation.RefusedStatement;
import java.util.Collection;
import java.util.List;

/**
 * The console's answers without what a guest must not see: names and account numbers of customers,
 * the names and reasons of operators, and anything another bank wrote, since that can contain both.
 * Free text is left out whole and not searched for names.
 */
final class GuestView {

    static final String CUSTOMER = "A customer";
    static final String OPERATOR = "an operator";

    private GuestView() {}

    static Desk of(Desk desk) {
        return new Desk(desk.now(), desk.inTransit(), desk.open().stream().map(GuestView::of).toList(),
                desk.refusedStatements().stream().map(GuestView::of).toList(),
                desk.finished().stream().map(GuestView::of).toList());
    }

    static OperatorConsole.History of(OperatorConsole.History history) {
        return new OperatorConsole.History(of(history.payment()), history.events().stream().map(GuestView::of).toList(),
                history.entries().stream().map(GuestView::of).toList(), history.settlementCycleId());
    }

    static IncomingConsole.History of(IncomingConsole.History history) {
        return new IncomingConsole.History(of(history.payment()),
                history.events().stream().map(e -> new IncomingConsole.Event(e.at(), e.what(), null)).toList(),
                history.entries().stream().map(GuestView::of).toList(),
                history.returns().stream().map(r -> new ReturnIncoming.Return(r.paymentId(), r.state(), r.failure(), OPERATOR, null, r.requestedAt())).toList(),
                history.returnable());
    }

    /** What a guest made is shown as they made it. */
    static PaymentBrowser.Listed of(PaymentBrowser.Listed p, Collection<Long> own) {
        if (own.contains(p.payerAccountId())) {
            return p;
        }
        return new PaymentBrowser.Listed(p.id(), p.state(), null, CUSTOMER, null, p.payeeBank() == null ? CUSTOMER : "a customer of " + p.payeeBank(),
                p.payeeBank(), p.amount(), p.currency(), null, p.rejectionReason(), p.returnsIncomingPayment(), p.createdAt(), p.updatedAt());
    }

    static IncomingConsole.Incoming of(IncomingConsole.Incoming p) {
        return new IncomingConsole.Incoming(p.id(), p.bankCode(), p.state(), p.amount(), p.currency(), "a customer of " + p.bankCode(),
                p.creditor() == null ? null : CUSTOMER, null, null, null, null, p.reasonCode(), null, p.expiresAt(), p.decidedAt(),
                p.settlementCycleId(), p.fromKnownAccount());
    }

    static LedgerEntry of(LedgerEntry entry) {
        return of(entry, null);
    }

    /** @param own the name of the reader's own account; null if they have none */
    static LedgerEntry of(LedgerEntry entry, String own) {
        List<LedgerEntry.Line> lines = entry.lines().stream().map(line -> line.customer()
                ? new LedgerEntry.Line(line.account().equals(own) ? "Your account" : CUSTOMER, line.debit(), line.credit(), true) : line).toList();
        return new LedgerEntry(entry.id(), entry.type(), entry.currency(), entry.createdAt(), lines);
    }

    static RefusedStatement of(RefusedStatement s) {
        return new RefusedStatement(s.bankCode(), s.cycleId(), s.currency(), s.businessDate(), s.kind(), null, null, null,
                s.firstRefusedAt(), s.lastRefusedAt(), s.times(), s.laterWaiting(), s.resolvedAt());
    }

    static SettlementController.ExceptionRow of(SettlementController.ExceptionRow e) {
        String closedBy = e.resolvedBy() == null || e.resolvedBy().equals(SettlementController.ExceptionRow.BY_ITSELF)
                ? e.resolvedBy() : OPERATOR;
        return new SettlementController.ExceptionRow(e.id(), e.kind(), null, e.bankCode(), e.cycleId(), e.paymentId(), e.incomingPaymentId(),
                e.paymentState(), e.paymentAmount(), null, e.bookedAmount(), e.currency(), e.bookedAt(), e.raisedAt(),
                closedBy, null, e.resolvedAt());
    }

    private static Desk.Item of(Desk.Item item) {
        Desk.Conflict conflict = item.conflict();
        return new Desk.Item(of(item.payment()), conflict == null ? item.explanation() : null, item.nextCheckAt(),
                item.canResolve(), item.resolvableFrom(), item.retryableEvent(), item.neverSent(),
                conflict == null ? null : new Desk.Conflict(conflict.reportId(), conflict.kind(), null, conflict.bankCode(),
                        conflict.reportedStatus(), conflict.receivedAt()));
    }

    private static PaymentSummary of(PaymentSummary p) {
        return new PaymentSummary(p.id(), p.state(), CUSTOMER, p.payeeBank() == null ? CUSTOMER : "a customer of " + p.payeeBank(),
                p.payeeBank(), p.amount(), p.currency(), p.rejectionReason(), p.createdAt(), p.changedAt());
    }

    private static PaymentEvent of(PaymentEvent e) {
        return new PaymentEvent(e.at(), e.kind(), e.what(), e.durationMs(), e.outcome(), null,
                e.operator() == null ? null : OPERATOR);
    }
}
