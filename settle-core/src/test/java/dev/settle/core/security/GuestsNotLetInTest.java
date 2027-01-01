package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.settle.core.customers.SignUpSettings;
import java.time.Clock;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/** Guests are let in only where both a login is required and somebody turned guest access on. */
class GuestsNotLetInTest {

    static final SignUpSettings SIGN_UP = new SignUpSettings(true, 5, 200, 100);
    static final GuestSettings ON = new GuestSettings(true, Duration.ofMinutes(15), 100);
    static final GuestSettings OFF = new GuestSettings(false, Duration.ofMinutes(15), 100);

    @Test
    void notUnlessBothAreTurnedOn() {
        SecuritySettings login = new SecuritySettings(true, "operator", "a long enough password", "t");
        SecuritySettings noLogin = new SecuritySettings(false, null, null, null);
        for (GuestLogin closed : new GuestLogin[] {new GuestLogin(login, OFF, SIGN_UP, null, Clock.systemUTC()),
                new GuestLogin(noLogin, ON, SIGN_UP, null, Clock.systemUTC())}) {
            assertThat(closed.options().guest()).isFalse();
            var request = new MockHttpServletRequest();
            assertThat(closed.enter(request, new MockHttpServletResponse()).getStatusCode().value()).isEqualTo(404);
            assertThat(request.getSession(false)).isNull();
        }
    }

    @Test
    void anOperatorCannotBeCalledGuest() {
        SecuritySettings login = new SecuritySettings(true, "Guest", "a long enough password", "t");
        assertThatThrownBy(() -> new GuestLogin(login, ON, SIGN_UP, null, Clock.systemUTC())).hasMessageContaining("must not be \"guest\"");
    }
}
