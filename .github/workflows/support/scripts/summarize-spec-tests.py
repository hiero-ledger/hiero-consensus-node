# SPDX-License-Identifier: Apache-2.0
"""Markdown summary of a sharded Ethereum spec tests run (873-call-ethereum-spec-tests.yaml).

Usage: summarize-spec-tests.py <results-dir> <fork>...

<results-dir> holds one folder per shard (shard-<n>/), each with one folder per fork (<fork>/junit.xml, exit-code,
output.log, report.html). Prints the per-fork counts added up over all shards and, for every fork with failures, the
failing tests grouped by test function with their reason.
"""

import collections
import os
import re
import sys
import xml.etree.ElementTree as ET

MAX_ROWS_PER_FORK = 50
MAX_CASES_SHOWN = 10
MAX_REASON_LEN = 160
COUNTS = ("tests", "failures", "errors", "skipped")


def reason_of(element):
    text = (element.get("message") or element.text or "").strip()
    line = text.splitlines()[0] if text else "(no message)"
    # Drop the module path of the exception class, e.g. execution_testing.base_types....Storage.Error.
    line = re.sub(r"^(?:[a-z_][a-z0-9_]*\.)+(?=[A-Z])", "", line)
    # Per-test addresses and 32-byte storage keys hide that cases fail the same way (and push the want/got part past
    # the length limit): replace addresses with <address>, keys with their number.
    line = re.sub(r"\b0x[0-9a-fA-F]{40}\b", "<address>", line)
    line = re.sub(r"\b0x[0-9a-fA-F]{64}\b", lambda m: str(int(m.group(0), 16)), line)
    if len(line) > MAX_REASON_LEN:
        line = line[: MAX_REASON_LEN - 1] + "…"
    return line.replace("|", "\\|")


def shard_dirs(results_dir):
    def number(name):
        match = re.fullmatch(r"shard-(\d+)", name)
        return int(match.group(1)) if match else None

    names = [n for n in os.listdir(results_dir) if number(n) is not None] if os.path.isdir(results_dir) else []
    return [(number(n), os.path.join(results_dir, n)) for n in sorted(names, key=number)]


def main():
    results_dir, forks = sys.argv[1], sys.argv[2:]
    shards = shard_dirs(results_dir)

    print("### Ethereum Spec Tests")
    print()
    print(f"Results of {len(shards)} shard(s).")
    print()
    print("| Fork | Total | Passed | Failed | Errors | Skipped | Notes |")
    print("|---|---:|---:|---:|---:|---:|---|")
    failing = []
    for fork in forks:
        totals = dict.fromkeys(COUNTS, 0)
        groups = collections.OrderedDict()
        notes = []
        reports = 0
        for number, shard_dir in shards:
            path = os.path.join(shard_dir, fork, "junit.xml")
            if not os.path.isfile(path):
                # No exit code file means the fork was still running when the step limit stopped it.
                finished = os.path.isfile(os.path.join(shard_dir, fork, "exit-code"))
                notes.append(f"{'no report' if finished else 'did not finish'} (shard {number})")
                continue
            reports += 1
            root = ET.parse(path).getroot()
            suites = [root] if root.tag == "testsuite" else list(root.iter("testsuite"))
            for key in COUNTS:
                totals[key] += sum(int(s.get(key, 0)) for s in suites)

            # Group failing cases by (kind, test function); parametrized cases share one row.
            for case in root.iter("testcase"):
                for kind in ("failure", "error"):
                    element = case.find(kind)
                    if element is None:
                        continue
                    name = case.get("name", "")
                    params = re.search(r"\[(.*)\]$", name)
                    test = f"{case.get('classname', '').replace('.', '/')}.py::{name.split('[', 1)[0]}"
                    group = groups.setdefault((kind, test), {"cases": [], "reasons": collections.Counter()})
                    group["cases"].append(params.group(1).replace("fork_Prague-", "") if params else "")
                    group["reasons"][reason_of(element)] += 1

        note = ", ".join(notes)
        if reports == 0:
            print(f"| `{fork}` | no report | | | | | {note} |")
            continue
        if totals["tests"] == 0:
            print(f"| `{fork}` | no tests (all deselected) | | | | | {note} |")
            continue
        passed = totals["tests"] - totals["failures"] - totals["errors"] - totals["skipped"]
        print(
            f"| `{fork}` | {totals['tests']} | {passed} | {totals['failures']} | {totals['errors']} "
            f"| {totals['skipped']} | {note} |"
        )
        if groups:
            failing.append((fork, totals, groups))

    if failing:
        print()
        print("#### Failures")
        for fork, totals, groups in failing:
            print()
            print(
                f"<details><summary><code>{fork}</code>: {totals['failures']} failed, "
                f"{totals['errors']} errors</summary>"
            )
            print()
            print("| Kind | Test | Cases | Reason |")
            print("|---|---|---:|---|")
            ordered = sorted(groups.items(), key=lambda item: -len(item[1]["cases"]))
            for (kind, test), group in ordered[:MAX_ROWS_PER_FORK]:
                cases = [c for c in group["cases"] if c]
                shown = ", ".join(f"`{c}`" for c in cases[:MAX_CASES_SHOWN])
                if len(cases) > MAX_CASES_SHOWN:
                    shown += f" … +{len(cases) - MAX_CASES_SHOWN} more"
                ((reason, _),) = group["reasons"].most_common(1)
                if len(group["reasons"]) > 1:
                    reason += f" (+{len(group['reasons']) - 1} other reasons)"
                count = len(group["cases"])
                print(f"| {'error' if kind == 'error' else 'failed'} | `{test}`<br>{shown} | {count} | {reason} |")
            if len(ordered) > MAX_ROWS_PER_FORK:
                print(f"| | … {len(ordered) - MAX_ROWS_PER_FORK} more tests, see the artifact | | |")
            print()
            print("</details>")
        print()
        print(
            "Full per-test results: `Ethereum Spec Tests Results` artifact "
            "(`shard-<n>/<fork>/report.html`, `shard-<n>/<fork>/junit.xml`, `shard-<n>/<fork>/output.log`)."
        )


if __name__ == "__main__":
    main()
