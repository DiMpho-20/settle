package dev.settle.core.api;

import dev.settle.core.payments.StatusReportHandler;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.core.security.ParticipantAuthentication;
import dev.settle.messages.PaymentStatusReport;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Endpoints that participant banks call. */
@RestController
class ParticipantController {

    private final StatusReportHandler handler;
    private final ParticipantRegistry participants;
    private final JsonMapper json;
    private final ParticipantAuthentication authentication;

    ParticipantController(StatusReportHandler handler, ParticipantRegistry participants, JsonMapper json,
                          ParticipantAuthentication authentication) {
        this.handler = handler;
        this.participants = participants;
        this.json = json;
        this.authentication = authentication;
    }

    @PostMapping(path = "/participants/{code}/status-reports", consumes = MediaType.APPLICATION_JSON_VALUE)
    StatusReportHandler.Handled statusReport(@PathVariable String code, @RequestBody String body,
            @RequestHeader(name = ParticipantAuthentication.HEADER, required = false) String token) {
        if (!authentication.accepts(token)) {
            throw new UnauthorizedException("missing or wrong " + ParticipantAuthentication.HEADER);
        }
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
