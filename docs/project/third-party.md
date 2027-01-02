# Third-Party Code

This page lists every library, tool and service that Settle depends on directly, and why each one was chosen. The aim is to use well-maintained libraries for solved problems, such as HTTP, connection pooling and migrations, and to write by hand what the project is about: the ledger, the payment states, the outbox, settlement and reconciliation.

Versions are pinned in the Maven files, `compose.yaml`, `compose.observability.yaml`, `requirements.txt` and the workflows. How they are checked for published vulnerabilities is in [Dependency Security](../testing/dependency-security.md).

## How Dependencies Are Evaluated

1. **Fit:** does it solve a problem that would be worse solved by hand?
2. **Visibility:** does it hide something this project should show? This is why there is no ORM, no message broker and no retry library.
3. **Maintenance:** is it actively maintained and widely used?
4. **License:** can it be used without obligations for Settle's own code?

## Runtime Dependencies

| Library | License | What it does | Why it was chosen |
|---|---|---|---|
| [Spring Boot](https://spring.io/projects/spring-boot) 4.2 | Apache-2.0 | HTTP, configuration, transactions, health checks | The common choice for Java services, with managed versions for almost everything below. See [ADR-0003](../adr/0003-backend-language-and-framework.md) |
| Spring `JdbcClient` | Apache-2.0 | Runs SQL written by hand | When a row is locked has to be visible in the code. See [ADR-0007](../adr/0007-explicit-sql-over-orm.md) |
| [Spring Security](https://spring.io/projects/spring-security) | Apache-2.0 | Operator login for an online deployment | Sessions, password checks and CSRF protection should not be written by hand |
| [PostgreSQL JDBC driver](https://jdbc.postgresql.org) 42.7 | BSD-2-Clause | Connects to the database | The official driver |
| [HikariCP](https://github.com/brettwooldridge/HikariCP) 7 | Apache-2.0 | Connection pool | Spring Boot's default, with a limit on waiting for a connection |
| [Flyway](https://github.com/flyway/flyway) 12 | Apache-2.0 | Database migrations in plain SQL | The accounting rules live in the database, so their SQL must be reviewable |
| [springdoc-openapi](https://springdoc.org) 3.3 with Swagger UI | Apache-2.0 | Interactive API documentation | Generated from the controllers, so it cannot fall behind them |
| [Micrometer](https://micrometer.io) 1.18 | Apache-2.0 | Metrics for Prometheus | Built into Spring Boot |
| [OpenTelemetry](https://opentelemetry.io) 1.68 | Apache-2.0 | Traces across Settle and the bank | An open standard that does not tie Settle to one viewer |

## Testing and Build Tools

| Tool | License | What it does | Why it was chosen |
|---|---|---|---|
| [JUnit](https://junit.org) 6 | EPL-2.0 | Test runner | The standard for Java |
| [AssertJ](https://assertj.github.io/doc/) 3.27 | Apache-2.0 | Readable assertions | Clear messages when a test fails |
| [Testcontainers](https://testcontainers.com) 2 | MIT | Starts a real PostgreSQL for tests | Locks, triggers and isolation levels cannot be tested against an imitation |
| [ArchUnit](https://www.archunit.org) 1.5 | Apache-2.0 | Checks which package may use which | Keeps the module boundaries true |
| [Playwright](https://playwright.dev/java/) 1.66 | Apache-2.0 | Runs the pages in a real browser | The console is used in a browser, so it has to be tested in one |
| [axe-core](https://github.com/dequelabs/axe-core-maven-html) 4.14 | MPL-2.0 | Checks every page against accessibility rules | Contrast and missing names are easy to break and hard to see |
| [JaCoCo](https://www.jacoco.org/jacoco/) 0.8 | EPL-2.0 | Code coverage in the CI summary | Works with Maven and needs no outside service |
| [Maven](https://maven.apache.org) with its wrapper | Apache-2.0 | Builds all modules | Predictable, and nothing to install first |
| [MkDocs](https://www.mkdocs.org) 1.6 and [Material](https://squidfunk.github.io/mkdocs-material/) 9.8 | BSD-2-Clause, MIT | Builds this site from Markdown | The pages stay plain files that are reviewed with the code |

## Local Services

These run in Docker Compose. Only PostgreSQL is needed to run Settle.

| Service | What it does |
|---|---|
| [PostgreSQL](https://www.postgresql.org) 18 | The system of record. See [ADR-0004](../adr/0004-postgresql-system-of-record.md) |
| [Prometheus](https://prometheus.io) and [Grafana](https://grafana.com) | Metrics and the dashboard. See [Observability](../design/observability.md) |
| [Jaeger](https://www.jaegertracing.io) | Shows traces |
| [k6](https://k6.io) | Load tests, on demand. See [Load Testing](../design/load-testing.md) |

## External Services

| Service | Role |
|---|---|
| [GitHub](https://github.com) | Repository, issues and CI with GitHub Actions |
| [Render](https://render.com) | Prepared for hosting, not in use yet. See [Deployment](../deployment.md) |
| [Netlify](https://www.netlify.com) | Hosts this site |

Settle talks to no real bank, payment network or paid API.
