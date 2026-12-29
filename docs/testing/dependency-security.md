# Dependency security

Which parts of Settle are checked for published vulnerabilities, what the first check found, and what it cannot see. A clean result means that no *published* vulnerability is known for the versions in use. It does not mean that there is none.

## How it is watched

| What | By | When |
|---|---|---|
| Java libraries, test libraries and documentation packages | `security.yml` with [OSV-Scanner](https://google.github.io/osv-scanner/) | Every Monday, on demand, and on pull requests that change a dependency |
| Packages inside all six container images | The same job | The same |
| New versions | Dependabot, `.github/dependabot.yml` | Weekly |
| Alerts for libraries and GitHub Actions | Dependabot alerts, once enabled in the repository settings | When an advisory is published |

The job fails if a library has a known vulnerability with a fixed version, or if one of Settle's own two images has one of severity 7 or higher. Findings in images that others publish are listed on the run's summary page and do not fail it, because only their publishers can fix them.

The Java libraries are read from a bill of materials that Maven writes, so libraries brought in by others are included.

## Result of 28 December 2026

| Component | Checked | Found | Done |
|---|---|---|---|
| 179 Java libraries | OSV data | None | springdoc updated to 3.3.1 all the same, see below |
| 29 Python packages | OSV data | None | Nothing needed |
| `eclipse-temurin:25-jre`, the base of Settle's images | OSV data | 47, of which 22 had a fix, 10 of severity 7 or higher | Both Dockerfiles now install Ubuntu's updates. 7 with a fix remain, none of severity 7 or higher |
| Java runtime 25.0.5.1 | Compared with [Oracle's security baseline](https://www.oracle.com/java/technologies/javase/25-0-5-1-relnotes.html) | It is the current one | Nothing needed. The next one is due on 19 January 2027 |
| Swagger UI 5.36.0 | Latest version. Its npm packages checked as they resolve today | None | See the limits below |
| GitHub Actions | Compared by hand with the 66 advisories OSV has for Actions | None for the ones used | They are pinned to commits |
| Secrets in 99 commits | gitleaks | One false alarm: `scripts/demo.sh` passes shell variables to `curl` | Nothing needed |
| Configuration and log statements | Read | No secret in a log line. The passwords in `compose.yaml` and the defaults are for local use, and every port is open to the local computer only | Nothing needed |

**springdoc.** Version 3.3.0 could show one caller's `Host` header in the API description given to another ([release notes](https://newreleases.io/project/github/springdoc/springdoc-openapi/release/v3.3.1), GHSA-x95v-pjqx-w86x). The scanner did not know about it. That is why Dependabot's updates matter beside the scan.

### Images that others publish

None had a newer version with fixes on that day.

| Image | Findings | With a fix | Severity 7 or higher, with a fix | Used for |
|---|---|---|---|---|
| `postgres:18-alpine` | 71 | 71 | 2 | The database |
| `grafana` 13.4.1 | 93 | 75 | 26 | Local dashboard |
| `prometheus` v3.17.0 | 13 | 11 | 1 | Local metrics |
| `jaeger` 2.23.0 | 38 | 38 | 16 | Local traces |
| `k6` 2.4.0 | 34 | 34 | 14 | Load tests, on demand |

"With a fix" means that the affected package has a fixed version. The image must be rebuilt with it by its publisher.

- In `postgres`, more than 60 findings are in the Go library inside `gosu`, a small program that changes the user when the container starts. The most severe one is in a Kerberos server that the image does not run.
- The other four are never deployed. Compose opens their ports to the local computer only.
- The 7 that remain in Settle's images are in `pebble`, a service manager that Ubuntu ships and Settle never starts.

## What is not covered

- **The Java runtime.** Scanners do not recognise it inside the image. Compare it with Oracle's baseline after each quarterly update.
- **Exact versions inside Swagger UI.** Its JavaScript is packed into one file that no longer names them.
- **GitHub Actions** are not part of the weekly scan, because the scanner found nothing to read in the workflow files. Dependabot alerts cover them.
- **The hosted database** of a deployment belongs to the hosting provider.
- **Settle's own code.** Tests cover its rules, but no static security analyser runs on it.

## Doing it by hand

```bash
go install github.com/google/osv-scanner/v2/cmd/osv-scanner@v2.8.1
./mvnw -q org.cyclonedx:cyclonedx-maven-plugin:2.9.1:makeAggregateBom -DoutputFormat=json -DincludeTestScope=true
osv-scanner scan source -L target/bom.json -L requirements.txt
docker compose build --pull --no-cache
osv-scanner scan image settle-settle-core:latest
```

`--no-cache` matters. Docker otherwise reuses the layer with the system updates from the day it was first built.

When something is found: read what the vulnerability needs in order to work, update to the nearest compatible version that has the fix, and run the full test suite. If there is no fix, add the finding here with the reason it is accepted.
