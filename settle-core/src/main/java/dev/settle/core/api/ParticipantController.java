package dev.settle.core.api;

import dev.settle.core.payments.StatusReportHandler;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.messages.PaymentStatusReport;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Endpoints that participant banks call. {@link ParticipantTokenCheck} has checked their token. */
@RestController
class ParticipantController {

    private final StatusReportHandler handler;
    private final ParticipantRegistry participants;
    private final JsonMapper json;

    ParticipantController(StatusReportHandler handler, ParticipantRegistry participants, JsonMapper json) {
        this.handler = handler;
        this.participants = participants;
        this.json = json;
    }

    @PostMapping(path = "/participants/{code}/status-reports", consumes = MediaType.APPLICATION_JSON_VALUE)
    StatusReportHandler.Handled statusReport(@PathVariable String code, @RequestBody String body) {
        if (participants.find(code).isEmpty()) {
            throw new NotFoundException("unknown participant " + code);
        }
        PaymentStatusReport report;
        try {
            report = json.readValue(body, PaymentStatusReport.class);
        } catch (JacksonException | IllegalArgumentException | NullPointerException e) {
            throw new BadRequestException("invalid status report: " + e.getMessage());
        }
        return handler.handle(code, report, body);
    }
}
