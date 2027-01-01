# Testing quickstart

The short version, for anyone adding a feature: **a feature is not done until a test would fail without it, and `./mvnw verify` is green.** The full story is in the [testing strategy](strategy.md).

## 1. Add a test

| You changed | Put the test in |
|---|---|
| The ledger, payments, outbox or API | `settle-core/src/test/java/dev/settle/core/`, in the matching package |
| The simulated bank | `participant-simulator/src/test/java/` |
| A message between banks | `settle-messages/src/test/java/` |

Annotate a test that needs the database with `@IntegrationTest`. It gets a real PostgreSQL, and the invariant checker runs after each test method, so a test that leaves broken books fails even if its own assertions pass.

Cover what should happen, and what should be refused.

## 2. Run it

From the repository root, with Docker running:

```bash
# one test class, while you work on it
./mvnw -pl settle-core -am test -Dtest=LedgerTest -Dsurefire.failIfNoSpecifiedTests=false

# everything, before you push
./mvnw verify
```

CI also looks at the format and for likely mistakes. The same on your own machine, with Node.js for the second line:

```bash
./mvnw verify -Panalysis -DskipTests
npx --yes eslint@10.17.0 --config .github/lint/eslint.config.mjs settle-core/src/main/resources/static load
```

The rules are in `.github/lint`. An exception needs its reason in that file.

## 3. Check that the test can fail

Break the rule on purpose, for example by removing a lock or a condition, and run the test again. If it still passes, it proves nothing yet. Put the code back afterwards.

If the rule protects money, add it to the list in `scripts/check-safeguards.py`. The script then does this every night in a copy of the code. `scripts/check-safeguards.py outbox` runs only the entries with that word in their name.

## 4. Update the mapping

If the test covers an invariant, add it to the [invariant-to-test mapping](strategy.md#invariant-to-test-mapping).

## Code coverage

CI shows the coverage of every run on its summary page (Actions, then the run), by module and by package. To measure it yourself:

```bash
./mvnw clean verify -Pcoverage
./mvnw jacoco:report -Pcoverage
python3 .github/scripts/coverage-summary.py
```

`settle-core/target/site/jacoco/index.html` then shows it line by line. Use it to find code that no test runs. A covered line is not a tested one, so step 3 still matters. There is no minimum, and the chaos runs and the console's JavaScript are not counted.

## Replaying a random test

Property tests print their seed. Run the same case again with:

```bash
./mvnw verify -Dsettle.seed=<seed>
```

## Browser tests

They need a Chrome or Chromium, which they do not download:

```bash
SETTLE_BROWSER=/usr/bin/google-chrome ./mvnw -pl settle-core -am test -Pbrowser
```

Without the variable, Playwright looks for an installed Chrome. A picture of the page at the end of each test is in `settle-core/target/browser`. For one page alone, add `-Dtest=HomepageBrowserTest -Dsurefire.failIfNoSpecifiedTests=false`.

## Chaos runs

They kill the processes and break the network at random. CI does two short runs on every push and longer ones every night. To run one yourself:

```bash
./mvnw -pl settle-core -am test -Pchaos
```

The options are in [Chaos testing](../design/chaos-testing.md#a-chaos-run).

## The concurrency benchmark

It takes longer, so it is not part of `verify`:

```bash
./mvnw -pl settle-core test -Pbenchmark
```

The results so far are in the [concurrency experiment](../design/concurrency-experiments.md).
