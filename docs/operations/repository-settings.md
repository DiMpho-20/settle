# Repository settings

Settings on GitHub that are not files in the repository. Only its owner can change them, so this page records what they should be.

## Protect `main`

A merge to `main` is deployed. Without protection, a push can go there directly and a pull request can be merged while its checks fail.

Under **Settings, Branches, Add classic branch protection rule**, for the pattern `main`:

| Setting | Value | Why |
|---|---|---|
| Require a pull request before merging | On | Nothing reaches `main` unseen |
| Require approvals | Off | The project has one maintainer, who cannot approve their own pull request |
| Require status checks to pass | On, with the six below | Tests decide, not memory |
| Do not allow bypassing the above settings | On | The rule would otherwise not hold for the owner, who is the only one pushing |
| Allow force pushes, Allow deletions | Off | History stays |

The required checks:

- Build and test
- Code analysis
- Console in a browser
- Chaos run
- Compose stack and demo
- Documentation builds

GitHub lists a check only after it has run once, so "Code analysis" can be added after the first pull request that contains it.

## About

On the repository's first page, the gear next to **About**:

- **Website:** `https://dm20-settle.onrender.com`
- **Topics:** `java`, `spring-boot`, `postgresql`, `payments`, `ledger`, `distributed-systems`

## Security

Under **Settings, Advanced Security**: private vulnerability reporting, Dependabot alerts, secret scanning and push protection are on.
