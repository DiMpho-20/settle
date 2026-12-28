# Known gaps

Weaknesses that are known and not fixed.

| Gap | Priority |
|---|---|
| [Vulnerable dependencies](#vulnerable-dependencies) | P1 |
| [Refused statements hold up later ones](#refused-statements) | P2, R-15 |
| [A bank's answer can be very large](#large-answers) | P2 |
| [Many refunds to one locked customer](#many-refunds-to-one-locked-customer) | P3 |
| [Old idempotency keys](#old-idempotency-keys) | P3 |

## Vulnerable dependencies

No version in use has been checked against published vulnerabilities. Dependabot alerts will do that for the Maven dependencies in `pom.xml`, the GitHub Actions and the packages in `requirements.txt`. These need a separate check:

- the operating system packages and the Java runtime in the images `eclipse-temurin`, `postgres`, `grafana`, `prometheus`, `jaeger` and `k6`;
- the Swagger UI files packed inside the springdoc library;
- the project's own code, its configuration and its secrets.

## Refused statements

A statement that cannot be used is refused, for example because its totals do not add up or its text contains control characters. Settle asks again at every interval, and that bank's later statements wait until a good one arrives. The log is the only place that says so. R-15 will show it to operators.

## Large answers

Settle limits how long a bank's answer may take, but not how large it may be ([ADR-0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md)). A bank that sends fast can make Settle hold a large answer in memory.

## Many refunds to one locked customer

Six rejections at the same moment for one customer whose account is locked can hold up payments to other banks for up to 2 s ([ADR-0014](../adr/0014-every-wait-for-the-database-is-bounded.md)).

## Old idempotency keys

Keys stored before migration V14 keep the weaker fingerprint, because the original request is not stored.
