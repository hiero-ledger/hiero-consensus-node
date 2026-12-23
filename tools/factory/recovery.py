# SPDX-License-Identifier: Apache-2.0
"""Turn one settled CI failure into at most one local repair and a new human review."""

import hashlib
import json
import subprocess
from argparse import Namespace
from pathlib import Path
from uuid import uuid4

from . import claims, github
from .triage import clean


def simulation_target(number, owner):
    """A named open head can exercise the workflow without a publication or live claim."""
    pr = github.single_pr(number)
    target = dict(
        head_repository=(pr["headRepository"] or {}).get("nameWithOwner"),
        head_branch=pr["headRefName"],
        base=pr["baseRefName"],
    )
    if pr["isDraft"] or not all(target.values()):
        raise claims.Unavailable("Simulation requires an open, non-draft PR with a source branch")
    return dict(
        number=number,
        owner=owner,
        target=target,
        head_sha=pr["headRefOid"],
        artifacts=str(claims.OUTPUT / "runs" / f"simulation-{number}-{uuid4().hex[:12]}"),
    )


def failures(checks):
    # Pin the job ID as well as its name. A rerun can replace a check on the same commit.
    keys = ("job_id", "url", "name", "category", "steps", "result")
    return sorted(
        [{k: c.get(k) for k in keys} for c in checks if c.get("category") in claims.SUPPORTED],
        key=lambda item: json.dumps(item, sort_keys=True),
    )


def published(context):
    claims.confirmed_publication(
        context["number"],
        context["owner"],
        context["head_sha"],
        context["target"],
        expected=context["publication"],
    )


def validate(context, order, owner):
    """Check the same failure at acquisition and each repair, verification, review and approval gate."""
    if (
        order["number"] != context["number"]
        or owner != context["owner"]
        or order["head_sha"] != context["head_sha"]
        or order["base_sha"] != context["base_sha"]
        or any(order.get(k) != v for k, v in context["target"].items())
        or (order["fork"] and not context["dry_run"])
        or order["draft"]
        or order["mergeable"] == "CONFLICTING"
        or set(order["blockers"]).intersection({"pending-ci", "incomplete-ci"})
        or failures(order["failed_checks"]) != context["failures"]
    ):
        raise claims.Unavailable("Monitored PR, destination or failing jobs changed")
    claims.read_record(context["ci"], "CI")
    if not context["dry_run"]:
        published(context)


def trigger(packet, ci, owner):
    dry = ci["dry_run"]
    latest = ci["latest"]
    if (
        ci["number"] != packet["number"]
        or owner != packet["owner"]
        or ci["status"] != "failed"
        or latest["status"] != "failed"
        or latest.get("observed_sha") != ci["expected_sha"]
        or ci["source"] != ("existing_head" if dry else "publication")
        or (dry and ci["expected_sha"] != packet["head_sha"])
        or not latest.get("base_sha")
    ):
        raise claims.Unavailable("CI did not fail on the exact monitored head")
    if latest["counts"]["pending"] or latest["counts"]["incomplete"]:
        raise claims.Unavailable("Wait for a complete CI result before recovery")
    jobs = failures(latest["issues"])
    kinds = {j["category"] for j in jobs}
    if len(kinds) != 1 or any(j["result"] not in {"FAILURE", "ERROR"} for j in jobs):
        raise claims.Unavailable("Expected one supported compilation, formatting or test failure category")
    data = Path(ci["report"]).read_bytes()
    if json.loads(data) != ci:
        raise claims.Unavailable("CI report changed before recovery")
    context = dict(
        number=packet["number"],
        owner=owner,
        dry_run=dry,
        kind=kinds.pop(),
        failures=jobs,
        head_sha=ci["expected_sha"],
        base_sha=latest["base_sha"],
        target=packet["target"],
        ci=dict(path=ci["report"], sha256=hashlib.sha256(data).hexdigest()),
    )
    if not dry:
        ref = json.loads((claims.claim_directory(packet["number"]) / "publication.json").read_text())
        if ci.get("source_report") != ref["path"]:
            raise claims.Unavailable("CI observation does not match the latest publication")
        context["publication"] = ref
        published(context)
    return context


def run(args, packet, ci):
    from . import processing

    result = dict(dry_run=ci["dry_run"], republished=False, head_sha=ci["expected_sha"], ci_report=ci["report"])
    if ci["status"] != "failed":
        return dict(result, status="not_triggered", reason=f"CI status is {ci['status']}")
    try:
        context = trigger(packet, ci, args.owner)
        # This is a real local worktree even in a simulation. processing.run has no
        # approval or publication step. Its own dry_run flag only previews a queue.
        batch = processing.run(
            Namespace(
                numbers=[packet["number"]],
                limit=1,
                owner=args.owner,
                lease_minutes=120,
                ai=args.ai,
                max_retries=args.max_retries,
                allow_fork_format=args.allow_fork_format and ci["dry_run"],
                dry_run=False,
                recovery=context,
            )
        )
        item = batch["results"][0]
        return dict(result, **item, report=batch["report"])
    except (RuntimeError, ValueError, OSError, subprocess.TimeoutExpired) as exc:
        return dict(result, status="blocked", reason=clean(str(exc)))


def render(result):
    lines = [f"Local recovery  {result['status']}"]
    for key in ("reason", "error", "worktree", "patch", "test_report", "report"):
        if result.get(key):
            lines.append("  " + clean(result[key]))
    if result.get("human_approval") == "pending":
        extra = " --simulation" if result["dry_run"] else ""
        lines.append(f"Fresh approval required. Inspect with ./factory approval {result['number']}{extra}")
    return "\n".join(lines)
