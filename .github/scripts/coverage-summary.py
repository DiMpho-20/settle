"""Prints the JaCoCo coverage reports as Markdown, for the summary page of a CI run.

Run it from the repository root, after the reports are written (see docs/testing/quickstart.md).
"""

import csv
import sys
from collections import Counter
from pathlib import Path

MODULES = ["settle-core", "participant-simulator", "settle-messages"]
CORE_PACKAGE = "dev.settle.core"


def percent(counts, kind):
    covered = counts[f"{kind}_COVERED"]
    total = covered + counts[f"{kind}_MISSED"]
    # Rounded down, so that 100% always means everything.
    return f"{covered * 1000 // total / 10:.1f}% ({covered}/{total})" if total else "–"


def table(heading, rows):
    print(f"| {heading} | Lines | Branches |")
    print("|---|---:|---:|")
    for name, counts in rows:
        print(f"| {name} | {percent(counts, 'LINE')} | {percent(counts, 'BRANCH')} |")
    print()


modules = {}
core_packages = {}
for module in MODULES:
    report = Path(module, "target/site/jacoco/jacoco.csv")
    if not report.is_file():
        sys.exit(f"no coverage report at {report}")
    modules[module] = Counter()
    with report.open(encoding="utf-8") as rows:
        for row in csv.DictReader(rows):
            counts = Counter({key: int(value) for key, value in row.items() if key.endswith(("_MISSED", "_COVERED"))})
            modules[module].update(counts)
            if module == "settle-core":
                package = row["PACKAGE"].removeprefix(CORE_PACKAGE).lstrip(".") or "(application)"
                core_packages.setdefault(package, Counter()).update(counts)

total = Counter()
for counts in modules.values():
    total.update(counts)
if not total["LINE_COVERED"]:
    sys.exit("the reports show no covered line, so coverage was not recorded")

print("## Code coverage\n")
table("Module", [*modules.items(), ("**Total**", total)])
print("<details><summary>settle-core by package</summary>\n")
table("Package", sorted(core_packages.items()))
print("</details>")
