package dev.settle.core.support;

import dev.settle.core.incoming.IncomingPayment;
import dev.settle.core.incoming.ReceiveInstruction;
import dev.settle.messages.CreditTransferInstruction;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import org.springframework.boot.test.context.TestComponent;
import tools.jackson.databind.json.JsonMapper;

/** Instructions that a bank sends for Settle's customers. */
@TestComponent
public class IncomingMessages {

    private final ReceiveInstruction receive;
    private final JsonMapper json;

    IncomingMessages(ReceiveInstruction receive, JsonMapper json) {
        this.receive = receive;
        this.json = json;
    }

    public static CreditTransferInstruction instruction(String bank, String account, String amount, Currency currency) {
        String id = UUID.randomUUID().toString();
        return new CreditTransferInstruction("MSG-" + id, Instant.now(), "E2E-" + id, amount, currency.getCurrencyCode(),
                "Naledi Mokoena", "B-7", bank, "Sipho Dlamini", account, "SETTLE", "invoice 12", null);
    }

    public IncomingPayment receive(CreditTransferInstruction message) {
        return receive.receive(message.debtorAgent(), message, json.writeValueAsString(message));
    }

    public static CreditTransferInstruction withMessageId(CreditTransferInstruction m, String id) {
        return new CreditTransferInstruction(id, m.creationDateTime(), m.endToEndId(), m.amount(), m.currency(), m.debtorName(),
                m.debtorAccount(), m.debtorAgent(), m.creditorName(), m.creditorAccount(), m.creditorAgent(),
                m.remittanceInformation(), m.expiryDateTime());
    }

    public static CreditTransferInstruction withAmount(CreditTransferInstruction m, String amount) {
        return new CreditTransferInstruction(m.messageId(), m.creationDateTime(), m.endToEndId(), amount, m.currency(), m.debtorName(),
                m.debtorAccount(), m.debtorAgent(), m.creditorName(), m.creditorAccount(), m.creditorAgent(),
                m.remittanceInformation(), m.expiryDateTime());
    }

    public static CreditTransferInstruction expiring(CreditTransferInstruction m, Instant expiry) {
        return new CreditTransferInstruction(m.messageId(), m.creationDateTime(), m.endToEndId(), m.amount(), m.currency(), m.debtorName(),
                m.debtorAccount(), m.debtorAgent(), m.creditorName(), m.creditorAccount(), m.creditorAgent(),
                m.remittanceInformation(), expiry);
    }
}
