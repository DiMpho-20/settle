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
 * after every test. The background loops are off, so that a test decides when to call
 * {@code InstructionRelay.poll()} and {@code PaymentResolver.sweep()}. New payments are still sent
 * once right after they are accepted.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"settle.resolution.enabled=false", "settle.outbox.enabled=false",
                "settle.settlement.enabled=false", "settle.reconciliation.enabled=false"})
@Import({PostgresTestcontainer.class, LedgerFixtures.class, MutableClock.class, SimulatedCrashes.class})
@ExtendWith(InvariantCheckExtension.class)
public @interface IntegrationTest {}
