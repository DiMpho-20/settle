package dev.settle.core.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Guest access: looking around without an account. Off unless a deployment turns it on, and without
 * meaning while no login is required.
 *
 * @param sessionTimeout how long a guest may do nothing before the session ends
 * @param maxSessions how many guests there may be at once, at all instances together
 */
@ConfigurationProperties("settle.security.guest")
record GuestSettings(boolean enabled, @DefaultValue("15m") Duration sessionTimeout, @DefaultValue("100") int maxSessions) {}
