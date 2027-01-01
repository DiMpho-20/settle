package dev.settle.core;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.Scheduled;

/** Module boundaries from docs/architecture/overview.md, enforced as tests. */
@AnalyzeClasses(packages = "dev.settle.core", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule ledgerDependsOnNoOtherSettleModule = classes()
            .that().resideInAPackage("dev.settle.core.ledger..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage(
                    "dev.settle.core.ledger..", "dev.settle.core.db..", "java..", "javax.sql..", "org.springframework..", "org.jspecify..");

    @ArchTest
    static final ArchRule dbSupportDependsOnNoSettleModule = classes()
            .that().resideInAPackage("dev.settle.core.db..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.db..", "java..", "javax.sql..", "org.springframework..", "org.slf4j..");

    @ArchTest
    static final ArchRule invariantCheckerIsIndependentOfModuleCode = classes()
            .that().resideInAPackage("dev.settle.core.invariants..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.invariants..", "java..", "org.springframework..");

    @ArchTest
    static final ArchRule paymentsUseOnlyTheLedgerAndDbSupport = classes()
            .that().resideInAPackage("dev.settle.core.payments..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.payments..", "dev.settle.core.ledger..", "dev.settle.core.db..",
                    "dev.settle.core.paymentswitch..", "dev.settle.core.outbox..", "dev.settle.core.faults..",
                    "dev.settle.core.observability..", "io.micrometer..", "dev.settle.messages..", "java..", "org.springframework..", "org.slf4j..", "tools.jackson..");

    @ArchTest
    static final ArchRule paymentsDoNotKnowSettlement = noClasses()
            .that().resideInAnyPackage("dev.settle.core.payments..", "dev.settle.core.paymentswitch..")
            .should().dependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.settlement..", "dev.settle.core.reconciliation..", "dev.settle.core.incoming..");

    /** Names and emails are in one module, and the business modules cannot ask for them (ADR-0031). */
    @ArchTest
    static final ArchRule onlyTheEdgeKnowsCustomers = noClasses()
            .that().resideOutsideOfPackages("dev.settle.core.customers..", "dev.settle.core.api..", "dev.settle.core.security..", "dev.settle.core.console..")
            .should().dependOnClassesThat().resideInAPackage("dev.settle.core.customers..");

    /** Incoming payments share the cycles and the internal accounts with outgoing ones, and nothing depends on their storage. */
    @ArchTest
    static final ArchRule incomingPaymentsDoNotKnowSettlement = classes()
            .that().resideInAPackage("dev.settle.core.incoming..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.incoming..", "dev.settle.core.payments..", "dev.settle.core.ledger..",
                    "dev.settle.core.paymentswitch..", "dev.settle.core.db..", "dev.settle.core.faults..", "io.micrometer..",
                    "dev.settle.messages..", "java..", "org.springframework..", "org.slf4j..", "tools.jackson..");

    @ArchTest
    static final ArchRule settlementDoesNotKnowReconciliation = classes()
            .that().resideInAPackage("dev.settle.core.settlement..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.settlement..", "dev.settle.core.payments..", "dev.settle.core.incoming..", "dev.settle.core.centralbank..",
                    "dev.settle.core.ledger..", "dev.settle.core.paymentswitch..", "dev.settle.core.db..", "dev.settle.core.faults..",
                    "java..", "org.springframework..", "org.slf4j..");

    /** It stands for another institution, so it can know nothing of what happens inside Settle. */
    @ArchTest
    static final ArchRule theCentralBankKnowsNothingOfSettle = classes()
            .that().resideInAPackage("dev.settle.core.centralbank..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.centralbank..", "java..", "org.springframework..", "org.slf4j..");

    /** Reconciliation reports differences. It has no way to post a correction by itself. */
    @ArchTest
    static final ArchRule reconciliationCannotTouchTheLedger = noClasses()
            .that().resideInAPackage("dev.settle.core.reconciliation..")
            .should().dependOnClassesThat().resideInAnyPackage("dev.settle.core.ledger..");

    /** What only a simulator has uses the payments like any other client, and no payment depends on it. */
    @ArchTest
    static final ArchRule onlyTheApiUsesTheSimulation = noClasses()
            .that().resideOutsideOfPackages("dev.settle.core.simulation..", "dev.settle.core.api..")
            .should().dependOnClassesThat().resideInAnyPackage("dev.settle.core.simulation..");

    @ArchTest
    static final ArchRule switchNeverTouchesLedgerOrPayments = classes()
            .that().resideInAPackage("dev.settle.core.paymentswitch..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.paymentswitch..", "dev.settle.core.db..", "dev.settle.core.faults..",
                    "io.micrometer..", "dev.settle.messages..", "java..", "org.springframework..", "org.slf4j..", "tools.jackson..");

    /** It watches the business modules, so it cannot take part in what they do. */
    @ArchTest
    static final ArchRule observabilityKnowsNoBusinessModule = classes()
            .that().resideInAPackage("dev.settle.core.observability..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.observability..", "dev.settle.core.db..", "dev.settle.messages..",
                    "io.micrometer..", "jakarta.servlet..", "java..", "org.springframework..", "org.slf4j..");

    /** It runs the jobs without knowing what they do. */
    @ArchTest
    static final ArchRule jobsKnowNoOtherSettleModule = classes()
            .that().resideInAPackage("dev.settle.core.jobs..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.jobs..", "io.micrometer..", "java..", "org.springframework..");

    /** Jobs that share a scheduler wait for each other, so that one stuck job stops them all (ADR-0013). */
    @ArchTest
    static void everyScheduledMethodHasASchedulerOfItsOwn(JavaClasses classes) {
        List<String> schedulers = classes.stream().flatMap(c -> c.getMethods().stream())
                .filter(method -> method.isAnnotatedWith(Scheduled.class))
                .map(method -> method.getAnnotationOfType(Scheduled.class).scheduler()).toList();
        assertThat(schedulers).isNotEmpty().doesNotContain("").doesNotHaveDuplicates();
        assertThat(schedulers).as("and it is one that is watched").containsExactlyInAnyOrderElementsOf(
                classes.get("dev.settle.core.jobs.BackgroundJobs").getMethods().stream()
                        .filter(method -> method.isAnnotatedWith(Bean.class)).map(JavaMethod::getName).toList());
    }

    @ArchTest
    static final ArchRule outboxDoesNotKnowWhatItCarries = classes()
            .that().resideInAnyPackage("dev.settle.core.outbox..", "dev.settle.core.faults..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.outbox..", "dev.settle.core.faults..", "java..", "org.springframework..");

    @ArchTest
    static final ArchRule idempotencyKnowsNothingAboutPayments = classes()
            .that().resideInAPackage("dev.settle.core.idempotency..")
            .should().onlyDependOnClassesThat()
            .resideInAnyPackage("dev.settle.core.idempotency..", "dev.settle.core.db..", "java..", "org.springframework..");

    @ArchTest
    static final ArchRule nothingOutsideTheLedgerUsesItsRepository = noClasses()
            .that().resideOutsideOfPackage("dev.settle.core.ledger..")
            .should().dependOnClassesThat().haveSimpleName("LedgerRepository");

    @ArchTest
    static final ArchRule onlyTheApiUsesTheConsole = noClasses()
            .that().resideOutsideOfPackages("dev.settle.core.console..", "dev.settle.core.api..")
            .should().dependOnClassesThat().resideInAPackage("dev.settle.core.console..");
}
