package dev.settle.core.security;

import java.security.Principal;
import org.springframework.security.core.Authentication;

/**
 * What tells a guest from an operator. A guest has a session but no account and no password: it may
 * read the pages of the console and nothing else, and does not see who the customers are.
 */
public final class Guests {

    static final String NAME = "guest";
    static final String ROLE = "GUEST";

    private Guests() {}

    /**
     * Whether personal data has to be left out for this caller. Everyone who signed in as something
     * other than an operator counts as a guest. Without a login there is nobody to tell apart.
     */
    public static boolean isGuest(Principal caller) {
        return caller != null && !has(caller, WebSecurity.ROLE);
    }

    /** Whether it is somebody who signed up. In the console they are guests like all others. */
    public static boolean isCustomer(Principal caller) {
        return caller != null && has(caller, WebSecurity.CUSTOMER);
    }

    private static boolean has(Principal caller, String role) {
        return caller instanceof Authentication login && login.getAuthorities().stream()
                .anyMatch(authority -> ("ROLE_" + role).equals(authority.getAuthority()));
    }
}
