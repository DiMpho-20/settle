package dev.settle.core.api;

import dev.settle.core.security.SecuritySettings;
import java.security.Principal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tells the console whether a login is in force and who is signed in. */
@RestController
class SessionController {

    record Session(boolean loginRequired, String user) {}

    private final SecuritySettings settings;

    SessionController(SecuritySettings settings) {
        this.settings = settings;
    }

    @GetMapping("/session")
    Session session(Principal principal) {
        return new Session(settings.enabled(), principal == null ? null : principal.getName());
    }
}
