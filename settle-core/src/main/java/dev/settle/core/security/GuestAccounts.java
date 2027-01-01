package dev.settle.core.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

/**
 * Which accounts a guest may use: the ones opened in the same session, and no others. They are kept in
 * the session, which all instances share and which ends after a few quiet minutes. The accounts then
 * stay in the ledger, and only an operator can use them.
 *
 * <p>This is not ownership as a bank has it. Settle has no customers who sign in, and an operator may
 * use every account.
 */
@Component
public class GuestAccounts {

    static final int MOST = 10;
    private static final String ATTRIBUTE = "settle.guest.accounts";

    /** Everyone but a guest may use every account. */
    public boolean mayUse(HttpServletRequest request, long account) {
        return !isGuest(request) || own(request).contains(account);
    }

    /** The guest's accounts; null for everyone else, who are not limited to any. */
    public List<Long> limitedTo(HttpServletRequest request) {
        return isGuest(request) ? own(request) : null;
    }

    public boolean mayOpenAnother(HttpServletRequest request) {
        return !isGuest(request) || own(request).size() < MOST;
    }

    public void opened(HttpServletRequest request, long account) {
        if (isGuest(request)) {
            ArrayList<Long> own = new ArrayList<>(own(request));
            own.add(account);
            request.getSession().setAttribute(ATTRIBUTE, own);
        }
    }

    private static boolean isGuest(HttpServletRequest request) {
        Principal caller = request.getUserPrincipal();
        return Guests.isGuest(caller);
    }

    @SuppressWarnings("unchecked")
    private static List<Long> own(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        Object own = session == null ? null : session.getAttribute(ATTRIBUTE);
        return own == null ? List.of() : (List<Long>) own;
    }
}
