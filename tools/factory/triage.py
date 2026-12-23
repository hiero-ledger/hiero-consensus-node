# SPDX-License-Identifier: Apache-2.0
"""Turn head checks and current review threads into one work order per PR."""

import subprocess
from collections import Counter
from datetime import datetime, timezone

from . import github

# Lower numbers come first. An investigation is never authorization to edit.
ACTIONS = {
    "compile": (1, "Reproduce the compile failure with ./gradlew assemble :yahcli:fatModuleJar."),
    "formatting": (1, "Reproduce with ./gradlew spotlessCheck and compare flagged lines with the PR diff."),
    "dependency": (1, "Run ./gradlew checkAllModuleInfo checkVersionConsistency validatePomFiles."),
    "tests": (1, "Inspect the failed suite, isolate the test and compare with the base branch."),
    "review": (2, "Read the outstanding review and check each request against the current diff."),
    "coverage": (2, "Inspect the coverage report for uncovered changed lines and missing test cases."),
    "conflict": (2, "Inspect conflicts with the base branch and identify decisions for the author."),
    "infrastructure": (3, "Check runner setup, timeouts and artifact publishing before proposing code changes."),
    "investigate": (3, "Inspect the failed job or status and establish the cause before proposing a fix."),
}


def clean(value, limit=300):
    """Keep untrusted titles, paths and review excerpts on one printable line."""
    return "".join(c for c in " ".join(value.split()) if c.isprintable())[:limit]


def classify(name, steps, result):
    if result == "ACTION_REQUIRED":
        return "manual-action"
    if result in {"TIMED_OUT", "STARTUP_FAILURE"}:
        return "infrastructure"
    setup = (
        "Prepare ",
        "Harden ",
        "Set up ",
        "Initialize ",
        "Install ",
        "Checkout ",
        "Upload ",
        "Publish ",
        "Post ",
    )
    if steps and all(s.startswith(setup) for s in steps):
        return "infrastructure"
    if name == "Codeowners Check":
        return "approval"
    if name == "Auto Unapprove PR":
        return "review-automation"
    if name == "DCO":
        return "sign-off"
    if name in {"Assignee Check", "Title Check", "Milestone Check"}:
        return "metadata"
    if name == "CI Complete":
        return "summary"
    if "Spotless Check" in steps:
        return "formatting"
    if "Compile Application Code" in steps:
        return "compile"
    if "Gradle Dependency Scopes Check" in steps:
        return "dependency"
    if name.startswith("codecov/"):
        return "coverage"
    if "test" in name.lower() and any("test" in step.lower() for step in steps):
        return "tests"
    return "investigate"


def thread_details(thread):
    comments = thread["comments"]["nodes"]
    first = comments[0] if comments else {}
    return {
        "path": clean(thread["path"]),
        "line": thread["line"],
        "url": first.get("url"),
        "author": (first.get("author") or {}).get("login"),
        "excerpt": clean(first.get("bodyText", "")),
    }


def work_order(pr, logs=False):
    failures, actions, blockers = [], set(), set()
    for check in pr["checks"]:
        if check.get("status", "COMPLETED") != "COMPLETED":
            blockers.add("pending-ci")
            continue
        result = check.get("conclusion") or check.get("state") or check.get("status")
        if result not in github.FAILURES:
            if result in {"CANCELLED", "STALE"}:
                blockers.add("incomplete-ci")
            elif result not in {"SKIPPED", "SUCCESS", "NEUTRAL"}:
                blockers.add("pending-ci")
            continue
        name = check.get("name") or check.get("context") or "Unnamed check"
        steps = check.get("failed_steps", [])
        kind = classify(name, steps, result)
        run = (check.get("checkSuite") or {}).get("workflowRun") or {}
        failure = {
            "name": clean(name),
            "job_id": check.get("databaseId") or check.get("createdAt"),
            "category": kind,
            "result": result,
            "steps": [clean(s) for s in steps],
            "workflow": clean((run.get("workflow") or {}).get("name", "")),
            "url": check.get("detailsUrl") or check.get("targetUrl"),
        }
        failures.append(failure)
        if kind in ACTIONS:
            actions.add(kind)
        elif kind != "summary":
            blockers.add(kind)

    # CI Complete reflects its dependencies. Do not count it as a second incident.
    if not actions and any(f["category"] == "summary" for f in failures):
        actions.add("investigate")
    if logs:
        for failure in [f for f in failures if f["category"] in ACTIONS][:3]:
            try:
                failure.update(github.log_hints(failure["url"]))
            except (OSError, subprocess.TimeoutExpired):
                failure["logs"] = "unavailable"

    if pr["threads"] or pr["reviewDecision"] == "CHANGES_REQUESTED":
        actions.add("review")
    if pr["mergeable"] == "CONFLICTING":
        actions.add("conflict")
    if pr["reviewDecision"] == "REVIEW_REQUIRED":
        blockers.add("approval")
    if not pr["checks"]:
        blockers.add("no-checks")

    ordered = sorted(actions, key=lambda kind: (ACTIONS[kind][0], kind))
    return {
        "number": pr["number"],
        "title": clean(pr["title"]),
        "url": pr["url"],
        "author": (pr["author"] or {}).get("login"),
        "updated_at": pr["updatedAt"],
        "head_sha": pr["headRefOid"],
        "head_branch": pr.get("headRefName"),
        "head_repository": (pr.get("headRepository") or {}).get("nameWithOwner"),
        "head_default_branch": ((pr.get("headRepository") or {}).get("defaultBranchRef") or {}).get("name"),
        "base": pr["baseRefName"],
        "base_sha": pr.get("baseRefOid"),
        "fork": pr["isCrossRepository"],
        "draft": pr["isDraft"],
        "mergeable": pr["mergeable"],
        "review_decision": pr["reviewDecision"],
        "priority": f"P{ACTIONS[ordered[0]][0]}" if ordered else None,
        "actions": [{"kind": kind, "next_step": ACTIONS[kind][1]} for kind in ordered],
        "blockers": sorted(blockers),
        "failed_checks": failures,
        "review_threads": [thread_details(t) for t in pr["threads"]],
    }


def snapshot(prs):
    orders = [work_order(pr) for pr in prs]
    queue = [o for o in orders if o["actions"]]
    waiting = [o for o in orders if not o["actions"] and o["blockers"]]
    queue.sort(key=lambda o: (o["updated_at"], o["number"]), reverse=True)
    queue.sort(key=lambda o: o["priority"])
    return {
        "schema_version": 1,
        "repository": github.REPO,
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "summary": {
            "scanned": len(orders),
            "actionable": len(queue),
            "waiting": len(waiting),
            "no_findings": len(orders) - len(queue) - len(waiting),
            "categories": dict(Counter(a["kind"] for o in queue for a in o["actions"])),
        },
        "queue": queue,
        "waiting": waiting,
    }
