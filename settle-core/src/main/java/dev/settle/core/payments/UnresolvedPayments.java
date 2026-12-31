package dev.settle.core.payments;

import dev.settle.core.paymentswitch.Contact;
import dev.settle.core.paymentswitch.PaymentSwitch;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
        List<PaymentRepository.InFlight> open = payments.inFlight(now.minus(age), limit);
        Map<UUID, Contact> contacts = paymentSwitch.contacts(open.stream().map(o -> o.payment().id()).toList());
        return open.stream().map(o -> {
            Payment payment = o.payment();
            Contact contact = contacts.get(payment.id());
            return new UnresolvedPayment(payment, Duration.between(payment.createdAt(), now), o.nextCheckAt(),
                    contact.expiresAt(), contact.received(), contact.delivery(), contact.lastEnquiry());
        }).toList();
    }
}
