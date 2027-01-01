package dev.settle.core.api;

import dev.settle.core.customers.Customers;
import dev.settle.core.customers.SignUp;
import dev.settle.core.customers.SignUpSettings;
import dev.settle.core.security.SecuritySettings;
import dev.settle.core.security.SignUpLimit;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Opens an account for somebody new. Open to everyone; see ADR-0031. */
@RestController
class SignUpController {

    record Form(String firstName, String email, String password) {

        @Override
        public String toString() {
            return "Form";
        }
    }

    private final Customers customers;
    private final SignUpSettings settings;
    private final SecuritySettings security;
    private final SignUpLimit limit;

    SignUpController(Customers customers, SignUpSettings settings, SecuritySettings security, SignUpLimit limit) {
        this.customers = customers;
        this.settings = settings;
        this.security = security;
        this.limit = limit;
    }

    /** 204 if the form can be used, whether the email was known or not. Saying which would tell strangers who has an account. */
    @PostMapping("/sign-up")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void signUp(@RequestBody Form form, HttpServletRequest request) {
        if (!security.enabled() || !settings.enabled()) {
            throw new NotFoundException("Sign-up is not open here");
        }
        SignUp signUp = new SignUp(form.firstName(), form.email(), form.password());
        Duration pause = limit.take(request.getRemoteAddr());
        if (!pause.isZero()) {
            throw new TooManyRequestsException("too-many-sign-ups", "too many sign-ups from this address", pause);
        }
        if (customers.signUpsToday() >= settings.perDay()) {
            throw new TooManyRequestsException("too-many-sign-ups", "Settle takes no more new customers today", Duration.ofHours(1));
        }
        customers.signUp(signUp);
    }
}
