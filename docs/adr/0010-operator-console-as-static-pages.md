# ADR-0010: Operator console as static pages served by Settle

- **Status:** Accepted
- **Date:** 2026-12-22

## Context

Phase 6 gave operators safe repair actions, but only as HTTP calls. Someone deciding whether to refund a payment needs its history in front of them, and someone new to Settle needs to see a failure being handled. The roadmap planned a minimal console for Phase 10; it is more useful now, next to the repairs it exposes.

## Decision

- Two pages in **plain HTML, CSS and JavaScript**, in `settle-core/src/main/resources/static/console`. No framework, build step or new dependency.
- Settle serves them itself, so they share its origin and `docker compose up` needs nothing extra.
- The pages **decide nothing**. Settle says whether a payment can be resolved or retried, and refuses an unsafe action whatever the page shows.
- Reads that cross modules live in a `console` package that nothing but the API uses (checked by ArchUnit). It never writes. It reads other modules' tables directly, which is an exception to the module rules; the alternative was a public read method on every module for one screen.
- Pages poll. The desk refreshes every 2 seconds.

**Since then:** the deployment setup added a login ([Deployment](../deployment.md)), and Sprint 10 added a third page, for settlement, built the same way ([Operator console](../design/operator-console.md)). The decision stands.

## Alternatives considered

- **React with Vite.** Better for a growing interface, but it adds Node, a second build and a second set of dependencies for two pages. Worth revisiting if the console gains routing, forms or shared state.
- **Server-rendered templates.** No separate API to design, but the lab needs live updates in the browser anyway.
- **Server-sent events instead of polling.** Fewer requests, at the cost of connection handling. One operator polling a simulator does not justify it.

## Consequences

- The Java tests cover the endpoints and that the pages are served, not the browser behaviour.
- **There is no login.** Anyone who can reach Settle can use the repair actions, as before. This must change before Settle is reachable from the internet.
- The failure lab controls a bank through Settle. It is switched off together with the other `/sim` endpoints by `settle.simulation.endpoints-enabled=false`.
