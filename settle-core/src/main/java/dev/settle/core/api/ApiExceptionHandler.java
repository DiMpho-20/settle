package dev.settle.core.api;

import dev.settle.core.idempotency.IdempotencyInProgressException;
import dev.settle.core.idempotency.IdempotencyKeyReusedException;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.payments.PaymentValidationException;
import dev.settle.core.payments.RepairNotAllowedException;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.ProblemDetail;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import tools.jackson.core.JacksonException;

/** Maps domain and request errors to RFC 9457 problem details with a stable type per error. */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    static ProblemDetail problem(HttpStatus status, String type, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setType(type(type));
        return problem;
    }

    private static URI type(String name) {
        return URI.create("https://settle.dev/problems/" + name);
    }

    @ExceptionHandler(BadRequestException.class)
    ProblemDetail badRequest(BadRequestException e) {
        return problem(HttpStatus.BAD_REQUEST, "invalid-request", e.getMessage());
    }

    @ExceptionHandler(PaymentValidationException.class)
    ProblemDetail invalidPayment(PaymentValidationException e) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-payment", e.getMessage());
    }

    @ExceptionHandler(IdempotencyKeyReusedException.class)
    ProblemDetail keyReused(IdempotencyKeyReusedException e) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "idempotency-key-reused", e.getMessage());
    }

    @ExceptionHandler(IdempotencyInProgressException.class)
    ResponseEntity<ProblemDetail> inProgress(IdempotencyInProgressException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem(HttpStatus.CONFLICT, "idempotency-request-in-progress", e.getMessage()));
    }

    @ExceptionHandler(RepairNotAllowedException.class)
    ProblemDetail repairNotAllowed(RepairNotAllowedException e) {
        return problem(HttpStatus.CONFLICT, "repair-not-allowed", e.getMessage());
    }

    @ExceptionHandler(BankUnavailableException.class)
    ProblemDetail bankUnavailable(BankUnavailableException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "bank-unavailable", e.getMessage());
    }

    @ExceptionHandler(RequestTooLargeException.class)
    ProblemDetail tooLarge(RequestTooLargeException e) {
        return problem(HttpStatus.CONTENT_TOO_LARGE, "request-too-large", e.getMessage());
    }

    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException e, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof RequestTooLargeException tooLarge) {
                return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(tooLarge(tooLarge));
            }
        }
        String detail = e.getCause() instanceof JacksonException unreadable ? RequestJson.describe(unreadable)
                : "a JSON body is required";
        return handleExceptionInternal(e, problem(HttpStatus.BAD_REQUEST, "invalid-request", detail), headers, status, request);
    }

    /** Gives the errors that Spring describes the same types as Settle's own. */
    @Override
    protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers, HttpStatusCode status,
            WebRequest request) {
        if (body instanceof ProblemDetail problem && !String.valueOf(problem.getType()).startsWith("https:")) {
            if (status.isSameCodeAs(HttpStatus.BAD_REQUEST)) {
                problem.setType(type("invalid-request"));
            } else if (status.isSameCodeAs(HttpStatus.NOT_FOUND)) {
                problem.setType(type("not-found"));
            }
        }
        return super.createResponseEntity(body, headers, status, request);
    }

    /** An amount that fits the format but not the ledger. Everything else the ledger refuses here is a bug. */
    @ExceptionHandler(LedgerException.class)
    ProblemDetail ledger(LedgerException e) {
        if (e.reason() == LedgerException.Reason.AMOUNT_OUT_OF_RANGE) {
            return problem(HttpStatus.UNPROCESSABLE_CONTENT, "amount-out-of-range", "the amount would take a balance out of range");
        }
        return unexpected(e);
    }

    /** The caller learns nothing about the cause; the log has it, under the correlation id of the response. */
    @ExceptionHandler(Exception.class)
    ProblemDetail unexpected(Exception e) {
        log.error("Unexpected error", e);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "Settle could not process the request");
    }

    @ExceptionHandler(UnauthorizedException.class)
    ProblemDetail unauthorized(UnauthorizedException e) {
        return problem(HttpStatus.UNAUTHORIZED, "unauthorized", e.getMessage());
    }

    @ExceptionHandler(NotFoundException.class)
    ProblemDetail notFound(NotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "not-found", e.getMessage());
    }
}
