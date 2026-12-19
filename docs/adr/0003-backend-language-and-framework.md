# ADR-0003: Java and Spring Boot

- **Status:** Accepted (chosen by the project owner, 2026-12-19)
- **Date:** 2026-12-19

## Context

The backend needs precise control over database transactions, isolation levels and row locking, strong concurrency support, a mature testing ecosystem with real-database integration tests, and relevance to South African banks, payment companies and consultancies.

## Decision

- **Java 25** (the current LTS release) with **Spring Boot 4.x**, using Spring MVC on virtual threads.
- **Maven** multi-module build with the Maven wrapper (`settle-core`, `participant-simulator`, shared message contracts).
- The same stack is used for the simulated banks to keep cognitive load low.

## Alternatives considered

| Option | Strengths | Why not chosen |
|---|---|---|
| TypeScript / Node | Fastest to start for the author; huge ecosystem | Popular ORMs hide locking and isolation; single-threaded runtime makes in-process concurrency less representative; less bank-specific signal |
| Go | Excellent concurrency, tiny deployables | New language on top of a hard domain; less local career signal |
| Kotlin / Spring | Concise, same ecosystem | Adds a language to learn; Java is the more common requirement in target roles |

## Consequences

- Explicit transaction management via `TransactionTemplate` or `@Transactional` with chosen isolation levels.
- Access to Testcontainers, jqwik and ArchUnit.
- More boilerplate than TypeScript, partly offset by records and modern Java features.
