package dev.settle.core.api;

import dev.settle.core.console.Page;
import dev.settle.core.customers.InvalidSignUpException;
import dev.settle.core.customers.MoneyOnItsWayException;
import dev.settle.core.db.TemporaryDatabaseFailure;
import dev.settle.core.idempotency.IdempotencyInProgressException;
import dev.settle.core.idempotency.IdempotencyKeyReusedException;
import dev.settle.core.incoming.InvalidInstructionException;
import dev.settle.core.incoming.MessageIdReusedException;
import dev.settle.core.ledger.LedgerException;
import dev.settle.core.payments.InTransitGate;
import dev.settle.core.payments.PaymentValidationException;
import dev.settle.core.payments.RepairNotAllowedException;
import dev.settle.core.simulation.BankUnavailableException;
import java.net.URI;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import tools.jackson.core.JacksonException;

/** Maps domain and request errors to RFC 9457 problem details with a stable type per error. */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);
    private static final String RETRY_AFTER_SECONDS = "2";
    private static final Resource NO_SUCH_PAGE = new ClassPathResource("static/error/404.html");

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

    @ExceptionHandler(Page.InvalidCursorException.class)
    ProblemDetail invalidCursor(Page.InvalidCursorException e) {
        return problem(HttpStatus.BAD_REQUEST, "invalid-request", e.getMessage());
    }

    @ExceptionHandler(PaymentValidationException.class)
    ProblemDetail invalidPayment(PaymentValidationException e) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-payment", e.getMessage());
    }

    @ExceptionHandler(InvalidInstructionException.class)
    ProblemDetail invalidInstruction(InvalidInstructionException e) {
        return problem(HttpStatus.BAD_REQUEST, "invalid-request", e.getMessage());
    }

    @ExceptionHandler(MessageIdReusedException.class)
    ProblemDetail messageIdReused(MessageIdReusedException e) {
        return problem(HttpStatus.CONFLICT, "message-id-reused", e.getMessage());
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

    @ExceptionHandler(TooManyRequestsException.class)
    ResponseEntity<ProblemDetail> tooMany(TooManyRequestsException e) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(1, e.retryAfter().toSeconds())))
                .body(problem(HttpStatus.TOO_MANY_REQUESTS, e.type(), e.getMessage()));
    }

    @ExceptionHandler(InvalidSignUpException.class)
    ProblemDetail invalidSignUp(InvalidSignUpException e) {
        ProblemDetail problem = problem(HttpStatus.UNPROCESSABLE_CONTENT, "invalid-sign-up", e.getMessage());
        problem.setProperty("field", e.field());
        return problem;
    }

    @ExceptionHandler(MoneyOnItsWayException.class)
    ProblemDetail moneyOnItsWay(MoneyOnItsWayException e) {
        return problem(HttpStatus.CONFLICT, "money-on-its-way", e.getMessage());
    }

    @ExceptionHandler(RepairNotAllowedException.class)
    ProblemDetail repairNotAllowed(RepairNotAllowedException e) {
        return problem(HttpStatus.CONFLICT, "repair-not-allowed", e.getMessage());
    }

    @ExceptionHandler(BankUnavailableException.class)
    ProblemDetail bankUnavailable(BankUnavailableException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "bank-unavailable", e.getMessage());
    }

    @ExceptionHandler(ScenarioUnavailableException.class)
    ProblemDetail scenarioUnavailable(ScenarioUnavailableException e) {
        return problem(HttpStatus.CONFLICT, "scenario-unavailable", e.getMessage());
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

    /** Somebody who opens an address in a browser gets a page to read. Programs get problem details. */
    @Override
    protected ResponseEntity<Object> handleNoResourceFoundException(NoResourceFoundException e, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        String accepted = request.getHeader(HttpHeaders.ACCEPT);
        if (accepted != null && accepted.contains(MediaType.TEXT_HTML_VALUE)) {
            return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML).body(NO_SUCH_PAGE);
        }
        return super.handleNoResourceFoundException(e, headers, status, request);
    }

    /** Gives the errors that Spring describes the same types as Settle's own. */
    @Override
    protected ResponseEntity<Object> createResponseEntity(Object body, HttpHeaders headers, HttpStatusCode status,
            WebRequest request) {
        if (body instanceof ProblemDetail problem && !String.valueOf(problem.getType()).startsWith("https:")) {
            switch (HttpStatus.resolve(status.value())) {
                case BAD_REQUEST -> problem.setType(type("invalid-request"));
                case NOT_FOUND -> problem.setType(type("not-found"));
                case METHOD_NOT_ALLOWED -> problem.setType(type("method-not-allowed"));
                case NOT_ACCEPTABLE -> problem.setType(type("not-acceptable"));
                case UNSUPPORTED_MEDIA_TYPE -> problem.setType(type("unsupported-media-type"));
                case null, default -> { } // about:blank, which means that the status says it all
            }
        }
        return super.createResponseEntity(body, headers, status, request);
    }

    /** An amount that fits the format but not the ledger. Everything else the ledger refuses here is a bug. */
    @ExceptionHandler(LedgerException.class)
    ResponseEntity<ProblemDetail> ledger(LedgerException e) {
        if (e.reason() == LedgerException.Reason.AMOUNT_OUT_OF_RANGE) {
            return ResponseEntity.unprocessableContent()
                    .body(problem(HttpStatus.UNPROCESSABLE_CONTENT, "amount-out-of-range", "the amount would take a balance out of range"));
        }
        if (e.reason() == LedgerException.Reason.ACCOUNT_CLOSED) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(problem(HttpStatus.CONFLICT, "account-closed", "the account is closed"));
        }
        return unexpected(e);
    }

    /**
     * 503 if there was no capacity to do it now, otherwise 500. The caller learns nothing about the
     * cause; the log has it, under the correlation id of the response.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> unexpected(Exception e) {
        if (e instanceof InTransitGate.BusyException || TemporaryDatabaseFailure.is(e)) {
            log.warn("Temporarily unavailable: {}", NestedExceptionUtils.getMostSpecificCause(e).getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, RETRY_AFTER_SECONDS)
                    .body(problem(HttpStatus.SERVICE_UNAVAILABLE, "temporarily-unavailable",
                            "Settle could not do this just now. Send the same request again, with the same Idempotency-Key if it had one"));
        }
        log.error("Unexpected error", e);
        return ResponseEntity.internalServerError()
                .body(problem(HttpStatus.INTERNAL_SERVER_ERROR, "internal-error", "Settle could not process the request"));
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
