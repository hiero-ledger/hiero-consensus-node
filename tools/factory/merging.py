# SPDX-License-Identifier: Apache-2.0
"""Preview a PR or confirm one immediate, head-pinned squash merge."""

import os
import pwd
import subprocess
import sys
import time
from uuid import uuid4

from . import claims, github, monitoring, readiness
from .triage import clean

MERGE = """
    mutation($pr: ID!, $head: GitObjectID!) {
        mergePullRequest(input: {pullRequestId: $pr, expectedHeadOid: $head, mergeMethod: SQUASH}) {
            pullRequest { id number headRefOid baseRefName merged state mergeCommit { oid } }
        }
    }
"""
CONFIRM_SECONDS = 300


def inspect(args):
    pr = github.single_pr(args.number)
    if pr["number"] != args.number or (args.head and pr["headRefOid"] != args.head):
        raise claims.Unavailable("PR or head changed. Inspect the new revision before proceeding.")
    ci = monitoring.checks(pr)
    plan = readiness.assess(pr, ci)
    if args.worktree:
        plan["worktree"] = claims.check_tree(args.worktree, plan["head_sha"])
    plan["issues"] = ci["issues"]
    # PR readiness is useful even to read-only operators previewing an unpublished head.
    restrictions = []
    if not plan["viewer"] or plan["permission"] not in {"ADMIN", "MAINTAIN", "WRITE"}:
        restrictions.append("GitHub write access is required")
    try:
        plan["publication"] = claims.confirmed_publication(
            args.number, args.owner, plan["head_sha"], plan["target"]
        )
    except claims.Unavailable as exc:
        restrictions.append(str(exc))
    plan["execution_blockers"] = restrictions
    return plan


def describe(plan):
    target = plan["target"]
    lines = [
        f"#{plan['number']}  {plan['title']}",
        plan["url"],
        f"Squash  {target['head_branch']}  {plan['head_sha']}",
        f"Into    {target['base']}  {plan['base_sha']}",
        f"GitHub  {plan['viewer']} ({plan['permission']})  ·  merge state {plan['merge_state']}",
        f"CI  {plan['ci_status']}  ·  " + "  ".join(f"{n} {k}" for k, n in plan["counts"].items()),
        "Approvals on this head  " + (", ".join(plan["approvers"]) or "none"),
        f"Merge readiness  {'blocked' if plan['blockers'] else 'ready'}",
    ]
    lines.extend("  " + reason for reason in plan["blockers"])
    lines.extend(f"  {issue['result']}  {issue['name']}" for issue in plan["issues"][:12])
    lines.extend("  Live merge blocked  " + reason for reason in plan["execution_blockers"])
    return "\n".join(clean(line, 600) for line in lines)


def confirm(plan):
    if not sys.stdin.isatty() or not sys.stderr.isatty():
        raise RuntimeError("A live merge requires an interactive terminal")
    phrase = f"merge {plan['number']} into {plan['target']['base']} {plan['head_sha']}"
    print(describe(plan), file=sys.stderr)
    print("Review the full PR. This authorizes one immediate LIVE squash merge.", file=sys.stderr)
    print(f"Type '{phrase}' to confirm  ", end="", flush=True, file=sys.stderr)
    if sys.stdin.readline().rstrip("\n") != phrase:
        raise RuntimeError("Merge confirmation did not match. No approval recorded.")
    return dict(operator=pwd.getpwuid(os.geteuid()).pw_name, at=claims.now().isoformat(timespec="seconds"))


def submit(plan):
    data = github.graphql(MERGE, pr=plan["pr_id"], head=plan["head_sha"])
    result = data["mergePullRequest"]["pullRequest"]
    commit = (result.get("mergeCommit") or {}).get("oid")
    if (
        result.get("id") != plan["pr_id"]
        or result.get("number") != plan["number"]
        or result.get("headRefOid") != plan["head_sha"]
        or result.get("baseRefName") != plan["target"]["base"]
        or result.get("merged") is not True
        or result.get("state") != "MERGED"
        or not readiness.SHA.fullmatch(commit or "")
    ):
        raise RuntimeError("GitHub did not confirm this exact merge")
    return commit


def record_path(number):
    directory = claims.OUTPUT / "merging" / str(number)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.resolve() != directory:
        raise RuntimeError("Unsafe merge artifact directory")
    return directory / f"{uuid4().hex}.json"


def workflow(args):
    live = args.command == "merge" and args.execute is True and args.dry_run is False
    if not live and not (args.dry_run is True and args.execute is False):
        raise ValueError("Choose exactly one of --dry-run or --execute")
    if (live or args.head is not None) and not readiness.SHA.fullmatch(args.head or ""):
        raise ValueError("Use the full lowercase PR head SHA with --head")
    plan = inspect(args)
    if not live:
        path = record_path(args.number)
        result = dict(plan, dry_run=True, merged=False, report=str(path), observed_at=claims.now().isoformat())
        claims.save_json(path, result)
        return result

    # Nothing in a previous decision, preview or receipt can answer this prompt.
    if plan["status"] != "ready" or plan["execution_blockers"]:
        return dict(plan, status="blocked", dry_run=False, merged=False)
    deadline = time.monotonic() + CONFIRM_SECONDS
    approval = confirm(plan)
    with claims.locked(args.number):
        if inspect(args) != plan or time.monotonic() >= deadline:
            raise claims.Unavailable("Merge evidence changed or confirmation expired. Review again.")
        path = record_path(args.number)
        result = dict(
            plan,
            status="unconfirmed",
            human_approval="consumed",
            approval=approval,
            dry_run=False,
            merged=None,
            report=str(path),
        )
        # Record the intent before the sole write. Never retry a lost response.
        claims.save_json(path, result)
        try:
            commit = submit(plan)
        except (
            RuntimeError,
            OSError,
            ValueError,
            KeyError,
            TypeError,
            AttributeError,
            subprocess.TimeoutExpired,
        ) as exc:
            result["error"] = "Check GitHub before any further action. " + clean(str(exc))
        else:
            result.update(status="merged", merged=True, merge_commit=commit)
        result["finished_at"] = claims.now().isoformat()
        try:
            claims.save_json(path, result)
        except OSError:
            result["error"] = "Could not save the final receipt. Check GitHub before any further action."
        return result


def render(result):
    lines = [describe(result)]
    if result["dry_run"]:
        lines.append("Dry run only. No approval granted or merge attempted.")
    elif result["merged"]:
        lines.append("Merge commit  " + result["merge_commit"])
    if result["human_approval"] == "required":
        lines.append("Separate human merge confirmation required.")
    if result.get("error"):
        lines.append(result["error"])
    if result.get("report"):
        lines.append("Report  " + clean(result["report"]))
    return "\n".join(lines)
