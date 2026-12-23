package dev.settle.core.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class SecuritySettingsTest {

    @Test
    void offNeedsNothing() {
        assertThatCode(() -> new SecuritySettings(false, null, null, null)).doesNotThrowAnyException();
    }

    @Test
    void onRefusesToStartWithoutAUserAStrongEnoughPasswordAndAParticipantToken() {
        assertThatThrownBy(() -> new SecuritySettings(true, "", "a long enough password", "t"))
                .hasMessageContaining("operator-username");
        assertThatThrownBy(() -> new SecuritySettings(true, "operator", "short", "t"))
                .hasMessageContaining("at least 12");
        assertThatThrownBy(() -> new SecuritySettings(true, "operator", "a long enough password", ""))
                .hasMessageContaining("participant-token");
    }
}
