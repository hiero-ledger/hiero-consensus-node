# SPDX-License-Identifier: Apache-2.0
"""Read-only CI observations for one fixed PR head, with bounded polling."""

import subprocess
import time
from pathlib import Path
from uuid import uuid4

from . import claims, github, readiness
from .triage import classify, clean

WAITING = {"awaiting_head", "no_checks", "pending"}
INTERVAL = 30
TIMEOUT = 900


def checks(pr):
    """Keep legacy statuses and Check Runs. Never infer success from an empty rollup."""
    counts = dict(passed=0, failed=0, pending=0, skipped=0, incomplete=0)
    issues = []
    for check in pr["checks"]:
        result = check.get("state") if "context" in check else check.get("conclusion")
        if "context" not in check and check.get("status") != "COMPLETED":
            result = check.get("status")
        if result == "SUCCESS":
            outcome = "passed"
        elif result in {"SKIPPED", "NEUTRAL"}:
            outcome = "skipped"
        elif result in github.FAILURES:
            outcome = "failed"
        elif result in {"CANCELLED", "STALE"}:
            outcome = "incomplete"
        else:
            outcome = "pending"
        counts[outcome] += 1
        if outcome in {"failed", "incomplete", "pending"}:
            name = clean(check.get("name") or check.get("context") or "Unnamed check")
            steps = [clean(step) for step in check.get("failed_steps", [])]
            issue = dict(
                name=name,
                result=result,
                steps=steps,
                url=check.get("detailsUrl") or check.get("targetUrl"),
                job_id=check.get("databaseId") or check.get("createdAt"),
            )
            if outcome == "failed":
                issue["category"] = classify(name, steps, result)
            issues.append(issue)
    if not pr["checks"]:
        status = "no_checks"
    elif counts["failed"]:
        status = "failed"
    elif counts["pending"]:
        status = "pending"
    elif counts["incomplete"] or not counts["passed"]:
        status = "incomplete"
    else:
        status = "passed"
    return dict(status=status, counts=counts, issues=issues, review_decision=pr.get("reviewDecision"))


def observe(packet, expected, *, awaiting=False):
    try:
        pr = github.single_pr(packet["number"])
    except github.NotOpen:
        return dict(status="closed")
    target = packet["target"]
    head = pr["headRefOid"]
    if (
        pr["number"] != packet["number"]
        or pr["headRefName"] != target["head_branch"]
        or (pr["headRepository"] or {}).get("nameWithOwner") != target["head_repository"]
        or pr["baseRefName"] != target["base"]
    ):
        return dict(status="retargeted", observed_sha=head)
    if head != expected:
        waiting = awaiting and head == packet["head_sha"]
        return dict(status="awaiting_head" if waiting else "superseded", observed_sha=head)
    ci = checks(pr)
    return dict(ci, observed_sha=head, base_sha=pr.get("baseRefOid"), merge_readiness=readiness.assess(pr, ci))


def run(
    packet, expected, *, dry_run, watch=False, interval=INTERVAL, timeout=TIMEOUT, source_report=None, settle=False
):
    """Record a snapshot immediately. Only watch when requested, never follow a different head."""
    directory = claims.OUTPUT / "publishing" / Path(packet["artifacts"]).name
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.resolve() != directory:
        raise RuntimeError("Unsafe CI artifact directory")
    path = directory / f"ci-{uuid4().hex}.json"
    report = dict(
        number=packet["number"],
        expected_sha=expected,
        dry_run=dry_run,
        source="existing_head" if dry_run else "publication",
        report=str(path),
        source_report=source_report,
        history=[],
    )
    if packet.get("inspection_tree"):
        report["worktree"] = packet["inspection_tree"]
    deadline = time.monotonic() + timeout
    awaiting = not dry_run
    while True:
        try:
            observation = observe(packet, expected, awaiting=awaiting)
        except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as exc:
            observation = dict(status="error", error=clean(str(exc)))
        if observation.get("observed_sha") == expected:
            awaiting = False
        report["history"].append(
            dict(
                at=claims.now().isoformat(timespec="seconds"),
                **{k: v for k, v in observation.items() if k in {"observed_sha", "status", "counts"}},
            )
        )
        report.update(status=observation["status"], latest=observation)
        claims.save_json(path, report)
        still_running = settle and report["status"] == "failed" and observation["counts"]["pending"]
        if not watch or (report["status"] not in WAITING and not still_running):
            return report
        remaining = deadline - time.monotonic()
        if remaining > 0:
            time.sleep(min(interval, remaining))
        if time.monotonic() >= deadline:
            report["status"] = "timeout"
            claims.save_json(path, report)
            return report


def render(report):
    label = "Existing head CI (dry run)" if report["dry_run"] else "Publication CI"
    lines = [f"{label}  {report['expected_sha']}  {report['status']}"]
    latest = report["latest"]
    if latest.get("observed_sha") and latest["observed_sha"] != report["expected_sha"]:
        lines.append("Observed head  " + latest["observed_sha"])
    if latest.get("counts"):
        lines.append("  ".join(f"{n} {k}" for k, n in latest["counts"].items()))
    if latest.get("error"):
        lines.append(latest["error"])
    for issue in latest.get("issues", [])[:12]:
        lines.append(clean(f"{issue['result']}  {issue['name']}  {issue.get('url') or ''}"))
    if latest.get("merge_readiness"):
        lines.append(readiness.render(latest["merge_readiness"]))
    lines.append("CI report  " + str(report["report"]))
    return "\n".join(lines)
