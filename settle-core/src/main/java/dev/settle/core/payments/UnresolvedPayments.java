package dev.settle.core.payments;

import dev.settle.core.paymentswitch.PaymentSwitch;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

/** Lists payments that have waited on another bank for longer than they should. */
@Component
public class UnresolvedPayments {

    private final PaymentRepository payments;
    private final PaymentSwitch paymentSwitch;
    private final Clock clock;

    UnresolvedPayments(PaymentRepository payments, PaymentSwitch paymentSwitch, Clock clock) {
        this.payments = payments;
        this.paymentSwitch = paymentSwitch;
        this.clock = clock;
    }

    public List<UnresolvedPayment> olderThan(Duration age, int limit) {
        Instant now = clock.instant();
        return payments.inFlight(now.minus(age), limit).stream()
                .map(open -> new UnresolvedPayment(open.payment(), Duration.between(open.payment().createdAt(), now),
                        open.nextCheckAt(), paymentSwitch.wasReceived(open.payment().id()),
                        paymentSwitch.deliveryOf(open.payment().id()).orElse(null),
                        paymentSwitch.lastEnquiryAbout(open.payment().id()).orElse(null)))
                .toList();
    }
}
