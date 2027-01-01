# Security policy

Settle is a simulator. It moves synthetic money between synthetic accounts and simulated banks. It has not been reviewed for use with real money or personal data, and must not be used for either.

## Reporting a vulnerability

Please do not open a public issue. Use **Report a vulnerability** on the repository's Security tab, which reaches the maintainer privately. Describe what an attacker can do, how to reproduce it, and the commit it was found on.

Only the latest commit on `main` receives fixes.

## What protects an installation

- **Local use:** `docker compose up` has no login and uses known passwords. Its ports are therefore open to the local computer only. Do not change that without the settings below.
- **Online use:** `SETTLE_SECURITY_ENABLED=true` requires an operator login for every page and endpoint except the health check, the sign-in page and the endpoints for banks. A bank proves itself with a token, and can have one of its own. Settle refuses to start with a short password or without the token. [Deployment](docs/deployment.md) has the details.
- **Database:** the application uses a role that cannot change or delete ledger history.
- **Input:** request bodies and banks' answers have a size limit, the number of connections is limited, unknown fields are refused, and the console shows text from outside only as text.
- **Dependencies:** libraries and images are scanned every week ([scope and results](docs/testing/dependency-security.md)).

## Known limits

- There is one operator login. Besides it there can be guests, who only look and see no names; they are off by default ([ADR-0016](docs/adr/0016-guest-access.md)). Failed sign-ins are slowed down by address, in the memory of each instance, so a restart forgets them.
- Traffic is encrypted only if whatever runs in front of Settle does it, as the hosting described in the deployment guide does.
- Open weaknesses are listed in [Known gaps](docs/testing/known-gaps.md).
