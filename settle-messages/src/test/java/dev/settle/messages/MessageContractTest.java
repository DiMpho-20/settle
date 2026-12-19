package dev.settle.messages;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Pins the wire format both applications rely on. */
class MessageContractTest {

    final JsonMapper json = JsonMapper.builder().build();

    @Test
    void instructionRoundTripsWithStableFieldNamesAndStringAmounts() {
        var instruction = new CreditTransferInstruction("msg-1", Instant.parse("2027-01-05T09:30:00Z"), "pay-1",
                "120.50", "ZAR", "Alice", "CUST-1", "SETTLE", "Bob", "B-100", "SIMA", "invoice 7");

        String wire = json.writeValueAsString(instruction);
        JsonNode node = json.readTree(wire);

        assertThat(node.propertyNames()).containsExactlyInAnyOrder("messageId", "creationDateTime", "endToEndId",
                "amount", "currency", "debtorName", "debtorAccount", "debtorAgent", "creditorName",
                "creditorAccount", "creditorAgent", "remittanceInformation");
        assertThat(node.get("amount").isString()).isTrue();
        assertThat(node.get("creationDateTime").asString()).isEqualTo("2027-01-05T09:30:00Z");
        assertThat(json.readValue(wire, CreditTransferInstruction.class)).isEqualTo(instruction);
    }

    @Test
    void statusReportRoundTrips() {
        var report = new PaymentStatusReport("rpt-1", Instant.parse("2027-01-05T09:30:01Z"), "msg-1", "pay-1",
                TransactionStatus.RJCT, StatusReason.INCORRECT_ACCOUNT_NUMBER, "no such account");

        String wire = json.writeValueAsString(report);

        assertThat(json.readTree(wire).get("transactionStatus").asString()).isEqualTo("RJCT");
        assertThat(json.readValue(wire, PaymentStatusReport.class)).isEqualTo(report);
    }

    @Test
    void rejectionWithoutReasonIsInvalid() {
        assertThatThrownBy(() -> new PaymentStatusReport("r", Instant.now(), "m", "e", TransactionStatus.RJCT, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
