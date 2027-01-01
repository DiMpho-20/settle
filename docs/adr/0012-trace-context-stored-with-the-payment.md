# ADR-0012: The trace context is stored with the payment

- **Status:** Accepted
- **Date:** 2026-12-26

## Context

Following a payment (O1) means tying together its log lines and trace spans. The usual tools do that for one request: they keep the trace context in the thread and pass it on in headers.

A payment outlives its request. The relay sends the instruction from another thread, retries happen seconds later, the resolver asks after a deadline, and after a crash all of this happens in a new process. With thread-bound context each of these would start a trace of its own, and the failures, which most need explaining, would be the hardest to follow.

## Decision

- The submission stores its **correlation id and W3C `traceparent`** in the payment's row, in the same transaction as the payment.
- Every later step reads both back and **continues that trace**. The database is the only thing that carries context between steps inside Settle.
- Between Settle and a bank both travel as **headers**, not as message fields. They describe the conversation, not the payment, and must not change what a message means.
- Instrumentation goes through the **Micrometer Observation API**, so one description of a step gives both its metric and its span. OpenTelemetry (OTLP) is the export format for traces, and Prometheus collects the metrics.
- Tracing and export are **optional**. A missing trace context or a missing collector changes nothing about how a payment is processed.

## Alternatives considered

- **Pass the context to the relay's thread in memory.** No columns, but the context is gone after a crash, and a retry from the next poll never had it.
- **Store it on the outbox event.** Enough for sending, but enquiries, reports and repairs need it too and do not use the outbox.
- **Use the payment id as correlation id.** Simple, but a client could not search with an id of its own, and a request refused before a payment exists would have none.
- **The OpenTelemetry Java agent.** Traces every SQL statement without code, but it cannot know that a poll two seconds later belongs to an earlier request.

## Consequences

- Two more columns per payment, and one lookup by primary key per later step.
- A trace can last as long as its payment. Tools that expect traces of a few seconds may show a long one in parts.
- Payments made before this version have neither value. Their payment id is used as correlation id.
