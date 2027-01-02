# Technology stack

Choices are evaluated against: correctness and transactional guarantees, concurrency support, data integrity, testing ecosystem, maintainability, developer experience, deployment simplicity and relevance to backend and fintech roles. Significant decisions are recorded as [ADRs](../adr/README.md).

Exact versions are pinned in `pom.xml` and the modules' own POMs.

## Summary

| Concern | Choice | ADR |
|---|---|---|
| Language | Java 25 (current LTS) | [0003](../adr/0003-backend-language-and-framework.md) |
| Framework | Spring Boot 4.x, Spring MVC on virtual threads | [0003](../adr/0003-backend-language-and-framework.md) |
| Build | Maven (multi-module) with the Maven wrapper | 0003 |
| Database | PostgreSQL (current stable major) | [0004](../adr/0004-postgresql-system-of-record.md) |
| Data access | Spring `JdbcClient` with explicit SQL; no JPA/Hibernate | [0007](../adr/0007-explicit-sql-over-orm.md) |
| Migrations | Flyway, plain SQL migrations | 0007 |
| Background work | In-process workers polling PostgreSQL with `FOR UPDATE SKIP LOCKED`, each with its own scheduler | [0006](../adr/0006-postgres-outbox-no-broker.md), [0013](../adr/0013-one-deadline-per-bank-call-one-scheduler-per-job.md) |
| Messaging | Transactional outbox table + relay; HTTP to simulated banks | [0006](../adr/0006-postgres-outbox-no-broker.md) |
| Simulated banks | Small Spring Boot apps in the same repository, separate processes | [0002](../adr/0002-modular-monolith-with-separate-simulators.md) |
| Testing | JUnit 6, AssertJ, Testcontainers, Playwright with axe-core, ArchUnit, seeded random tests | [chaos testing](../design/chaos-testing.md) |
| Containers | Docker, Docker Compose | 0002 |
| CI | GitHub Actions | — |
| Logging | Spring Boot logging, plain or structured JSON, with a correlation id per payment | [0012](../adr/0012-trace-context-stored-with-the-payment.md) |
| Metrics / tracing | Micrometer, Prometheus and Grafana; OpenTelemetry traces to Jaeger, optional | 0012 |
| Load testing | k6 | [load testing](../design/load-testing.md) |
| API docs | OpenAPI via springdoc | — |

## Language and framework

Compared Java/Spring Boot, TypeScript/Node and Go.

- **Java/Spring Boot (chosen).** Mature, explicit transaction management (`@Transactional` with isolation levels, or `TransactionTemplate` for precise control). JDBC exposes every PostgreSQL locking and isolation feature. Strongest test tooling for this project (Testcontainers, jqwik, ArchUnit). Dominant in South African banks and payment companies. Virtual threads give simple blocking code with high concurrency. Cost: more ceremony.
- **TypeScript/Node.** Fastest to start, but the popular ORM (Prisma) hides row locks and isolation control, pushing towards raw SQL anyway. Single-threaded event loop makes in-process concurrency tests less representative.
- **Go.** Excellent for concurrent network services and tiny deployables, but a new language on top of a demanding domain, with less bank-specific career signal locally.

## Data access: explicit SQL over ORM

The project's subject is exactly what ORMs abstract away: when rows are locked, what isolation level applies, when writes are flushed. Explicit SQL keeps `SELECT … FOR UPDATE`, conditional updates and constraint errors visible and testable. If query-building boilerplate becomes painful, jOOQ is the upgrade path (type-safe SQL generated from the schema) without changing the approach.

## Concurrency control

Ledger postings use **READ COMMITTED with explicit row locks in ascending account id order**, with automatic retries of serialization failures and deadlocks. **SERIALIZABLE** is reserved for transactions whose correctness depends on reads that locks cannot cover (candidate: settlement computation). A measured comparison with REPEATABLE READ, SERIALIZABLE and optimistic versioning is in [concurrency-experiments.md](../design/concurrency-experiments.md) and the policy is recorded in [ADR-0008](../adr/0008-concurrency-control-policy.md).

## Background work and messaging

PostgreSQL already provides everything needed for a reliable work queue at this scale: transactional writes, `FOR UPDATE SKIP LOCKED` for competing workers, and `LISTEN/NOTIFY` for low-latency wake-ups. A broker (RabbitMQ, NATS, Kafka) would add a second system whose writes cannot commit atomically with the ledger, which is precisely the problem the outbox solves. A broker is reconsidered only if a measured requirement (e.g. fan-out to many consumers, throughput beyond what polling sustains) appears.

Communication with simulated banks is HTTP with JSON: instructions and enquiries out, asynchronous status-report callbacks in. Asynchronous callbacks are what make delays, duplicates and reordering realistic.

## Testing tools

- **Testcontainers** runs real PostgreSQL in tests and CI.
- **Property tests** use a seeded `Random` that prints its seed for replay. jqwik was planned but is built on JUnit Platform 1, while Spring Boot 4 brings JUnit 6.
- **Network faults** (cut, refused and slow connections) come from a small proxy in the test sources. Toxiproxy was planned but adds a container without a need for it yet.
- **ArchUnit** enforces module boundaries as tests.

## Containerisation, CI/CD and deployment

- Docker images built with Spring Boot's layered jars or buildpacks.
- Docker Compose runs the full system locally.
- GitHub Actions runs build, unit, integration and concurrency tests on every push and pull request (Testcontainers works on hosted Ubuntu runners). Each push also gets two short chaos runs, and a nightly workflow does ten longer ones.
- Public hosting is prepared for Render ([Deployment](../deployment.md)) but not switched on yet.

## Observability

- Logs, plain or structured JSON, with a correlation id per payment propagated across Settle and simulated banks via HTTP headers.
- Micrometer metrics: payment throughput, latency percentiles, retries, `UNKNOWN` counts, outbox lag, dead letters.
- OpenTelemetry traces that follow a payment through Settle and the bank, and continue after a restart. See [Observability](../design/observability.md).

## Deliberately not used

| Technology | Why not (yet) |
|---|---|
| Kafka / RabbitMQ / NATS | No requirement a Postgres outbox cannot meet; adds a non-transactional second store |
| Kubernetes | Docker Compose covers every scenario in scope |
| Microservices for core modules | Would turn local transactions into distributed ones without benefit |
| JPA / Hibernate | Hides locking and flush behaviour that the project must make explicit |
| Event sourcing framework | The ledger is already append-only; a framework adds concepts without adding guarantees |
