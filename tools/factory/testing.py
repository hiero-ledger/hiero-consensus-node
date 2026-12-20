# SPDX-License-Identifier: Apache-2.0
"""Run focused tests in a clean test claim. A local pass does not clear CI."""

import hashlib
import json
import subprocess
import time
from contextlib import nullcontext
from pathlib import Path

from . import claims, github, repair, selection
from .diagnostics import junit, recurring


def run_group(tree, group, log):
    task = group["task"]
    args = [task, "--rerun"]
    for suite in group["classes"]:
        args.extend(["--tests", suite])
    results = tree / group["project"] / "build/test-results" / task.rsplit(":", 1)[1]
    start = time.time_ns()
    # Network names and ports can be shared across otherwise isolated HAPI worktrees.
    with claims.locked("hapi") if group["family"] == "hapi" else nullcontext():
        try:
            code = repair.gradle(tree, args, log)
        except subprocess.TimeoutExpired:
            code = 124
    counts = junit(results, start, group["classes"])
    if counts["failed"]:
        status = "failed"
    elif code:
        status = "build_error"
    elif counts["missing"] or counts.get("invalid_report") or not counts["executed"]:
        status = "inconclusive"
    else:
        status = "passed"
    return dict(counts, task=task, status=status, exit_code=code, log=str(log), results=str(results))


def history(directory, checks):
    """Only count previously recorded jobs matching evidence from this head."""
    previous = []
    for path in directory.parent.glob("*/test-plan.json"):
        if path.parent == directory or path.is_symlink() or path.stat().st_size > 1_000_000:
            continue
        try:
            previous.extend(json.loads(path.read_text())["ci"])
        except (OSError, ValueError, KeyError, TypeError):
            continue
    urls = {check["url"] for check in checks}
    return [item for item in recurring(checks + previous) if urls.intersection(item["jobs"])]


def clean_claim(state):
    order = claims.check_live(state)
    if repair.inspect_tree(state):
        raise RuntimeError("Test diagnostics require a clean claim worktree")
    return [c for c in order["failed_checks"] if c["category"] == "tests"]


def execute(number, owner, preview=False, expected_run=None, *, simulation=False):
    with claims.owned(number, owner, expected_run, simulation=simulation) as state:
        if state["kind"] != "tests":
            raise RuntimeError("Use repair and verify for formatting and compilation claims")
        checks = clean_claim(state)
        for check in checks:
            try:
                check.update(github.log_hints(check["url"]))
            except (OSError, subprocess.TimeoutExpired):
                check["logs"] = "unavailable"
        tree, directory = Path(state["worktree"]), Path(state["artifacts"])
        report = selection.automatic(state, checks)
        report.update(
            number=number,
            head_sha=state["head_sha"],
            ci=checks,
            results=[],
            status="planned",
            recurring=history(directory, checks),
        )
        claims.save_json(directory / "test-plan.json", report)
        if preview:
            return report
        if "test_attempts" not in state:
            # Older test claims shared the repair counter.
            state["test_attempts"], state["attempts"] = state["attempts"], 0
        if state["test_attempts"] >= repair.MAX_ATTEMPTS:
            raise RuntimeError("Test attempt limit reached")
        if not report["groups"]:
            raise RuntimeError(f"No safe focused test selection. Inspect {directory / 'test-plan.json'}")
        state["test_attempts"] += 1
        state["status"] = "test_incomplete"
        path = directory / f"tests-{state['test_attempts']}.json"
        state["test_report"] = str(path)
        report.update(status="incomplete", report=str(path))
        claims.save_json(path, report)
        for index, group in enumerate(report["groups"], 1):
            log = directory / f"tests-{state['test_attempts']}-{index}.log"
            result = run_group(tree, group, log)
            report["results"].append(result)
            claims.save_json(path, report)
            current = clean_claim(state)
            if {c["url"] for c in checks} != {c["url"] for c in current}:
                raise RuntimeError("CI jobs changed during testing. Refresh the diagnosis.")
        statuses = {r["status"] for r in report["results"]}
        report["status"] = next(
            (s for s in ("failed", "build_error", "inconclusive") if s in statuses),
            "inconclusive" if report["unresolved"] else "passed",
        )
        state["status"] = "tests_" + report["status"]
        claims.save_json(path, report)
        state["baseline_sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()
        return report
