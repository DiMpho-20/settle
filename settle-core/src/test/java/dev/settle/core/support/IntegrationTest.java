package dev.settle.core.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/**
 * Boots the application against a shared PostgreSQL Testcontainer and runs the invariant checker
 * after every test. The background resolver is off, so that a test decides when payments are
 * checked by calling {@code PaymentResolver.sweep()}.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "settle.resolution.enabled=false")
@Import({PostgresTestcontainer.class, LedgerFixtures.class, MutableClock.class})
@ExtendWith(InvariantCheckExtension.class)
public @interface IntegrationTest {}
