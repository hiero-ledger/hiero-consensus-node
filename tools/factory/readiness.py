# SPDX-License-Identifier: Apache-2.0
"""Evaluate one GitHub snapshot. Readiness never confers authority to merge."""

import hashlib
import json
import re

from . import github
from .triage import clean

SHA = re.compile(r"[0-9a-f]{40}")


def tip(pr, ref):
    return ((pr.get(ref) or {}).get("target") or {}).get("oid")


def fingerprint(records):
    # Replacement jobs and reviews can leave counts and conclusions unchanged.
    rows = sorted(json.dumps(row, sort_keys=True) for row in records)
    return hashlib.sha256("\n".join(rows).encode()).hexdigest()


def assess(pr, ci):
    """Use the monitor's exact check set, including legacy statuses and reruns."""
    repo = pr.get("repository") or {}
    head = pr.get("headRefOid")
    base = tip(pr, "baseRef")
    target = dict(
        head_repository=(pr.get("headRepository") or {}).get("nameWithOwner"),
        head_branch=pr.get("headRefName"),
        base=pr.get("baseRefName"),
    )
    reviews = pr.get("reviews", [])
    creator = (pr.get("author") or {}).get("login")
    approvals = sorted(
        author["login"]
        for review in reviews
        if review.get("state") == "APPROVED"
        and (review.get("commit") or {}).get("oid") == head
        and (author := review.get("author"))
        and author.get("__typename") == "User"
        and author.get("login")
        and creator
        and author["login"].casefold() != creator.casefold()
    )
    blockers = []
    if pr.get("state") != "OPEN" or pr.get("isDraft") is not False:
        blockers.append("PR must be open and out of draft")
    if (
        not pr.get("id")
        or repo.get("nameWithOwner") != github.REPO
        or pr.get("isCrossRepository") is not False
        or target["head_repository"] != github.REPO
        or not all(value and value.isprintable() for value in target.values())
        or target["head_branch"] == target["base"]
    ):
        blockers.append("A distinct source and target branch in this repository are required")
    if not SHA.fullmatch(head or "") or tip(pr, "headRef") != head:
        blockers.append("Source branch is missing or no longer matches the PR head")
    if not SHA.fullmatch(base or "") or not SHA.fullmatch(pr.get("baseRefOid") or ""):
        blockers.append("Target branch or PR base commit is unavailable")
    if pr.get("mergeable") != "MERGEABLE":
        blockers.append(f"Mergeability is {pr.get('mergeable') or 'unknown'}")
    if pr.get("mergeStateStatus") != "CLEAN":
        blockers.append(f"GitHub merge state is {pr.get('mergeStateStatus') or 'unknown'}")
    if pr.get("isInMergeQueue") is True:
        blockers.append("PR is already in the merge queue")
    elif pr.get("isInMergeQueue") is not False or "autoMergeRequest" not in pr:
        blockers.append("Merge queue or auto-merge state unavailable")
    if pr.get("autoMergeRequest") is not None:
        blockers.append("Auto-merge is already enabled")
    if repo.get("squashMergeAllowed") is not True:
        blockers.append("Squash merging is unavailable")
    if ci["status"] != "passed" or pr.get("rollup_state") != "SUCCESS":
        blockers.append(f"CI status {ci['status']} · GitHub rollup {pr.get('rollup_state') or 'unavailable'}")
    if pr.get("reviewDecision") != "APPROVED":
        blockers.append(f"GitHub review decision is {pr.get('reviewDecision') or 'missing'}")
    if any(review.get("state") == "CHANGES_REQUESTED" for review in reviews):
        blockers.append("An outstanding review requests changes")
    if not approvals:
        blockers.append("A GitHub user other than the author must approve this head")
    if pr.get("unresolved_threads") != 0:
        blockers.append(f"Unresolved review threads — {pr.get('unresolved_threads', 'unknown')}")
    return dict(
        status="blocked" if blockers else "ready",
        blockers=blockers,
        number=pr["number"],
        pr_id=pr.get("id"),
        title=clean(pr.get("title") or ""),
        url=f"https://github.com/{github.REPO}/pull/{pr['number']}",
        updated_at=pr.get("updatedAt"),
        target=target,
        head_sha=head,
        # baseRefOid can lag the branch tip even on a clean PR.
        base_sha=base,
        pr_base_sha=pr.get("baseRefOid"),
        mergeable=pr.get("mergeable"),
        merge_state=pr.get("mergeStateStatus"),
        review_decision=pr.get("reviewDecision"),
        approvers=approvals,
        unresolved_threads=pr.get("unresolved_threads"),
        ci_status=ci["status"],
        counts=ci["counts"],
        rollup=pr.get("rollup_state"),
        checks_sha256=fingerprint(pr["checks"]),
        reviews_sha256=fingerprint(reviews),
        viewer=pr.get("viewer"),
        permission=repo.get("viewerPermission"),
        method="SQUASH",
        human_approval="required",
    )


def render(result):
    lines = [f"Merge readiness  {result['status']}  ·  separate human confirmation required"]
    lines.extend("  " + clean(reason) for reason in result["blockers"])
    return "\n".join(lines)
