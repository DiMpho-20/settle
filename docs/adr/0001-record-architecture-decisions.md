# ADR-0001: Record architecture decisions

- **Status:** Accepted
- **Date:** 2026-12-19

## Context

Settle is meant to demonstrate defensible engineering decisions. Decisions made in conversation are easily lost or silently changed.

## Decision

Record every significant technical decision as a short ADR in `docs/adr/`, numbered sequentially. A decision is significant if reversing it would be costly or if an interviewer could reasonably ask "why did you do it this way?".

## Consequences

- Decisions are reviewable in pull requests like code.
- Superseded decisions remain visible, showing how the design evolved.
