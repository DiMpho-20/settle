package dev.settle.core.api;

import dev.settle.core.security.Guests;
import dev.settle.core.security.SecuritySettings;
import java.security.Principal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tells the console whether a login is in force and who is signed in. */
@RestController
class SessionController {

    /**
     * @param guest whether the caller may only look around; see docs/adr/0016-guest-access.md
     * @param customer whether it is somebody who signed up and has a page of their own; see docs/adr/0032-customers-look-around.md
     */
    record Session(boolean loginRequired, String user, boolean guest, boolean customer) {}

    private final SecuritySettings settings;

    SessionController(SecuritySettings settings) {
        this.settings = settings;
    }

    @GetMapping("/session")
    Session session(Principal principal) {
        return new Session(settings.enabled(), principal == null ? null : principal.getName(), Guests.isGuest(principal), Guests.isCustomer(principal));
    }
}
