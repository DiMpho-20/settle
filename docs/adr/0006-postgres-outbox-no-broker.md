# ADR-0006: PostgreSQL outbox and work queue instead of a message broker

- **Status:** Proposed
- **Date:** 2026-12-19

## Context

When Settle commits a payment state change it must also send a message to a participant. Writing to the database and sending a message are two operations; a crash between them either loses the message or sends one for a change that never committed (the dual-write problem).

## Decision

- Use a **transactional outbox**: the outgoing message is inserted into an `outbox_event` table in the same transaction as the state change.
- As built, the row says *what* to send; the message itself is created and stored at the first send, because it carries a short expiry ([design](../design/outbox.md)).
- An **outbox relay** worker claims events with `SELECT … FOR UPDATE SKIP LOCKED`, sends them over HTTP, and marks them sent. Delivery is at least once; receivers deduplicate by message id.
- Failed deliveries retry with exponential backoff and move to a **dead-letter** state after a limit, or when the message expires, visible to operators.
- Other background work (timeout sweeps, status enquiries, settlement) uses the same claim-by-`SKIP LOCKED` pattern. `LISTEN/NOTIFY` may be added to reduce polling latency.
- Inbound messages are recorded by message id before processing to make consumers idempotent.

## Alternatives considered

- **Kafka / RabbitMQ / NATS**: a broker cannot commit atomically with the ledger, so an outbox would still be needed; it adds an operational component without a current requirement. Revisit with a new ADR if a measured need (fan-out, throughput, cross-team consumers) appears.
- **Two-phase commit (XA)** across database and broker: rejected; complex, poorly supported, and blocks on coordinator failure.
- **Spring Modulith event publication registry**: provides a similar mechanism, but building the outbox explicitly is part of the project's learning goal.

## Consequences

- No lost messages for committed work (invariant M1) with one infrastructure component.
- Consumers must be idempotent (invariant M2).
- Polling adds some latency and database load; measured in Phase 9.
