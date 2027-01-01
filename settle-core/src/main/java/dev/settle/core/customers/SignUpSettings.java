package dev.settle.core.customers;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Sign-up. Without meaning while no login is required, since there is nobody to be then.
 *
 * @param enabled whether new customers are let in; those who have an account keep it either way
 * @param perHourAndAddress sign-ups from one network address in an hour
 * @param perDay sign-ups in 24 hours, from everywhere together
 * @param paymentsPerDay payments that one customer can make in 24 hours
 */
@ConfigurationProperties("settle.sign-up")
public record SignUpSettings(@DefaultValue("true") boolean enabled, @DefaultValue("5") int perHourAndAddress,
                             @DefaultValue("200") int perDay, @DefaultValue("100") int paymentsPerDay) {}
