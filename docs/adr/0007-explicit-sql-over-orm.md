# ADR-0007: Explicit SQL with Flyway instead of an ORM

- **Status:** Proposed
- **Date:** 2026-12-19

## Context

Settle's correctness depends on exactly when rows are locked, which isolation level applies and when writes reach the database. ORMs such as JPA/Hibernate abstract these behind dirty checking, flush ordering and lazy loading.

## Decision

- Use Spring's `JdbcClient` with hand-written SQL for all data access, kept inside each module's repository classes.
- Use **Flyway** with plain SQL migration files; the schema, constraints and triggers live in version-controlled SQL.
- Map rows to Java records explicitly.

## Alternatives considered

- **JPA / Hibernate**: familiar in enterprise Java, but hides locking and flush behaviour and complicates append-only modelling.
- **jOOQ**: type-safe SQL generated from the schema. A good upgrade path if hand-written SQL becomes error-prone; deferred to keep the build simple at first.
- **Liquibase**: equivalent to Flyway; Flyway's plain SQL files are simpler for this project.

## Consequences

- Every lock and condition is visible in code review.
- More mapping code to write and test.
- Constraint violations surface as SQL errors that must be translated into domain errors deliberately.
