package dev.settle.core.support;

import dev.settle.core.invariants.InvariantChecker;
import dev.settle.core.invariants.Violation;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.test.context.junit.jupiter.SpringExtension;

/** Fails any integration test that leaves the database violating an invariant. */
public class InvariantCheckExtension implements AfterEachCallback {

    @Override
    public void afterEach(ExtensionContext context) {
        InvariantChecker checker =
                SpringExtension.getApplicationContext(context).getBean(InvariantChecker.class);
        List<Violation> violations = checker.check();
        if (!violations.isEmpty()) {
            throw new AssertionError("Invariant violations after " + context.getDisplayName() + ":\n"
                    + violations.stream().map(Violation::toString).collect(Collectors.joining("\n")));
        }
    }
}
