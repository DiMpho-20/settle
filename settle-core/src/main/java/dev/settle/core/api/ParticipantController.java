package dev.settle.core.api;

import dev.settle.core.incoming.IncomingPayment;
import dev.settle.core.incoming.ReceiveInstruction;
import dev.settle.core.payments.StatusReportHandler;
import dev.settle.core.paymentswitch.ParticipantRegistry;
import dev.settle.messages.CreditTransferInstruction;
import dev.settle.messages.InstructionNotReceived;
import dev.settle.messages.PaymentStatusReport;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Endpoints that participant banks call. {@link ParticipantTokenCheck} has checked their token. */
@RestController
class ParticipantController {

    private final StatusReportHandler handler;
    private final ReceiveInstruction instructions;
    private final ParticipantRegistry participants;
    private final RequestJson json;

    ParticipantController(StatusReportHandler handler, ReceiveInstruction instructions, ParticipantRegistry participants,
                          RequestJson json) {
        this.handler = handler;
        this.instructions = instructions;
        this.participants = participants;
        this.json = json;
    }

    @PostMapping(path = "/participants/{code}/status-reports", consumes = MediaType.APPLICATION_JSON_VALUE)
    StatusReportHandler.Handled statusReport(@PathVariable String code, @RequestBody String body) {
        requireParticipant(code);
        return handler.handle(code, json.readBankMessage(body, PaymentStatusReport.class), body);
    }

    /** An instruction to credit one of Settle's customers. It is decided at once, and the answer says how. */
    @PostMapping(path = "/participants/{code}/instructions", consumes = MediaType.APPLICATION_JSON_VALUE)
    PaymentStatusReport instruction(@PathVariable String code, @RequestBody String body) {
        requireParticipant(code);
        return instructions.receive(code, json.readBankMessage(body, CreditTransferInstruction.class), body).report();
    }

    /** What became of an instruction: the answer it got, or a 404 that names it if it never arrived. */
    @GetMapping("/participants/{code}/instructions/{messageId}")
    ResponseEntity<Object> status(@PathVariable String code, @PathVariable String messageId) {
        requireParticipant(code);
        return instructions.statusOf(code, messageId).map(IncomingPayment::report)
                .map(report -> ResponseEntity.ok((Object) report))
                .orElseGet(() -> ResponseEntity.status(404).body(new InstructionNotReceived(messageId)));
    }

    private void requireParticipant(String code) {
        if (participants.find(code).isEmpty()) {
            throw new NotFoundException("unknown participant " + code);
        }
    }
}
