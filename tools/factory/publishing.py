# SPDX-License-Identifier: Apache-2.0
"""Human decisions, publication previews and one-use approval of an exact commit."""

import hashlib
import json
import os
import pwd
import subprocess
import sys
from pathlib import Path
from uuid import uuid4

from . import claims, delivery, github, monitoring, recovery, repair
from .triage import clean

DECISIONS = {"approve": "approved", "reject": "rejected", "revoke": "revoked"}


def destination(state, order):
    target = {key: order.get(key) for key in ("head_repository", "head_branch", "base")}
    if (
        order["number"] != state["number"]
        or order["base_sha"] != state["base_sha"]
        or not all(target.values())
        or target != state.get("target", target)
        or order["fork"] is not state.get("source_only", False)
        or (not order["fork"] and target["head_repository"] != github.REPO)
        or order["mergeable"] == "CONFLICTING"
    ):
        raise claims.Unavailable("PR destination, base or eligibility changed. Refresh the claim.")
    return target


def evidence(state):
    verified = repair.checked_report(state, "verification")
    review = repair.checked_report(state, "review")
    if (
        verified.get("passed") is not True
        or verified.get("diff_check") is not True
        or verified.get("files") != state["files"]
        or verified.get("patch") != state["patch"]
        or review.get("files") != state["files"]
        or review.get("verdict") != "passed"
        or review.get("findings") != []
        or review.get("rules_verdict", "passed") != "passed"
        or review.get("source_only") is not state.get("source_only", False)
        or review.get("verification_sha256", state["verification_sha256"]) != state["verification_sha256"]
    ):
        raise RuntimeError("Verification and independent review must pass for this exact patch")
    tests = verified.get("tests", [])
    java = state.get("ai") and state["kind"] != "formatting" and any(f.endswith(".java") for f in state["files"])
    if (java and not tests) or any(
        t.get("status") != "passed"
        or t.get("exit_code") != 0
        or not t.get("executed")
        or t.get("failed")
        or t.get("missing")
        or t.get("invalid_report")
        for t in tests
    ):
        raise RuntimeError("Incomplete or failing focused tests")
    preflight_sha = None
    if java:
        if not state.get("preflight") or verified.get("preflight") != state["preflight"]:
            raise RuntimeError("Missing pre-build agent decision")
        data = Path(state["preflight"]).read_bytes()
        preflight_sha = hashlib.sha256(data).hexdigest()
        if verified.get("preflight_sha256", preflight_sha) != preflight_sha:
            raise RuntimeError("Pre-build evidence changed")
        check_agent(state, json.loads(data), "pre-build")
    if state.get("ai") or "agent" in review:
        check_agent(state, review.get("agent", {}), "final")
    return dict(
        verification=state["verification"],
        verification_sha256=state["verification_sha256"],
        review=state["review"],
        review_sha256=state["review_sha256"],
        preflight_sha256=preflight_sha,
        scope=verified.get("scope", "Gradle verification"),
        tasks=verified["tasks"],
        tests=[{k: t[k] for k in ("task", "executed", "skipped", "failed")} for t in tests],
        agent_review=review.get("agent", {}).get("decision"),
    )


def check_agent(state, answer, stage):
    session = answer.get("thread_id")
    preflight = state.get("preflight_thread")
    if (
        answer.get("stage") != stage
        or answer.get("decision") != "approve"
        or answer.get("findings") != []
        or answer.get("head_sha") != state["head_sha"]
        or answer.get("patch_sha256") != state["patch_sha256"]
        or not session
        or session == state.get("repair_thread")
        or (stage == "pre-build" and session != preflight)
        or (stage == "final" and session == preflight)
    ):
        raise RuntimeError(f"Missing independent {stage} approval for this patch")


def inspect(state, commit=None):
    if state["status"] != "verified" or state.get("review_verdict") != "passed":
        raise RuntimeError("Run factory verify and factory review successfully before human approval")
    if not all(
        state.get(k)
        for k in ("patch_sha256", "verification_sha256", "review_sha256", "patch", "verification", "review")
    ):
        raise RuntimeError("Missing pinned evidence. Verify and review the patch again.")
    order = claims.check_live(state)
    target = destination(state, order)
    checks = evidence(state)
    patch = Path(state["patch"]).read_bytes()
    repair.require_patch(state, Path(state["worktree"]), patch)
    packet = {
        k: state[k]
        for k in (
            "number",
            "owner",
            "worktree",
            "artifacts",
            "expires_at",
            "kind",
            "head_sha",
            "base_sha",
            "files",
            "patch",
            "patch_sha256",
        )
    }
    packet.update(
        repository=github.REPO,
        url=order["url"],
        title=order["title"],
        target=target,
        delivery="patch_only" if order["fork"] else "pr_branch",
        blockers=order["blockers"],
        review_decision=order.get("review_decision"),
        review_threads=order.get("review_threads", []),
        actions=[item["kind"] for item in order["actions"]],
        jobs=claims.jobs(order, state["kind"]),
        checks=checks,
    )
    if state.get("recovery"):
        packet["recovery"] = state["recovery"]
        if state["recovery"]["dry_run"] and commit is not None:
            raise RuntimeError("A simulated recovery cannot authorize a live commit")
    if commit is not None:
        packet["commit"] = delivery.commit_info(packet, commit, order.get("head_default_branch"))
    return packet, patch.decode()


def latest(state):
    ref = state.get("human_decision")
    return claims.read_record(ref, "Human decision") if ref else None


def status(packet, decision):
    if not decision:
        return "pending"
    if decision.get("scope") == "dry_run_only":
        packet = {k: v for k, v in packet.items() if k != "commit"}
    elif decision.get("scope") != "publish" or not packet.get("commit"):
        return "stale"
    if decision.get("packet") != packet:
        return "stale"
    return decision["decision"]


def archive(packet, category, record):
    directory = claims.OUTPUT / "publishing" / Path(packet["artifacts"]).name
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    if directory.resolve() != directory:
        raise RuntimeError("Unsafe publication artifact directory")
    path = directory / f"{category}-{uuid4().hex}.json"
    record.update(report=str(path))
    claims.save_json(path, record)
    return {"path": str(path), "sha256": hashlib.sha256(path.read_bytes()).hexdigest()}


def describe(packet):
    target, checks = packet["target"], packet["checks"]
    lines = [
        f"#{packet['number']}  {packet['title']}",
        packet["url"],
        f"Source  {target['head_repository']}  {target['head_branch']}  {packet['head_sha']}",
        f"Base  {packet['repository']}  {target['base']}  {packet['base_sha']}",
        f"Delivery  {packet['delivery']}",
        f"Owner  {packet['owner']} until {packet['expires_at']}",
        f"Patch  {packet['patch']}",
        f"SHA-256  {packet['patch_sha256']}",
        f"Checks  {checks['scope']}  {' '.join(checks['tasks'])}",
        f"Evidence  {checks['verification']}",
        f"Independent review passed  {checks['review']}",
        f"GitHub review  {packet['review_decision'] or 'no decision'}",
        f"Open PR actions  {', '.join(packet['actions'])}",
        f"Remaining PR blockers  {', '.join(packet['blockers']) or 'none recorded'}",
    ]
    for test in checks["tests"]:
        lines.append(
            f"{test['task']}  {test['executed']} executed, {test['skipped']} skipped, {test['failed']} failed"
        )
    lines.extend(f"File  {name}" for name in packet["files"])
    for thread in packet["review_threads"]:
        lines.append(f"Open thread  {thread['path']}  line {thread['line']}  {thread['url']}")
    description = "\n".join(clean(line, 4096) for line in lines)
    if packet.get("recovery"):
        source = packet["recovery"]
        lines.append("Simulated CI recovery" if source["dry_run"] else "Post-publication CI recovery")
        lines.append("CI evidence  " + source["ci"]["path"])
        for job in source["failures"]:
            lines.append(f"Failed job  {job['name']}  {job['url'] or ''}")
    if packet.get("commit"):
        commit = packet["commit"]
        description += f"\nCommit  {commit['sha']}\nAuthor  {printable_diff(commit['author'])}"
        description += f"\nCommit message\n{printable_diff(commit['message'])}"
    return description


def printable_diff(diff):
    # Reviewers must see the entire patch, without terminal escape sequences or invisible overrides.
    return "".join(c if c == "\n" or c.isprintable() else ascii(c)[1:-1] for c in diff)


def confirm(command, packet, diff, previous):
    if not sys.stdin.isatty() or not sys.stderr.isatty():
        raise RuntimeError("A human decision requires an interactive terminal")
    print(describe(packet), file=sys.stderr)
    print(f"Current human decision  {status(packet, previous)}", file=sys.stderr)
    if previous:
        print(f"Previous decision by {clean(previous['operator'])}  {clean(previous['reason'])}", file=sys.stderr)
    if diff:
        print(printable_diff(diff), file=sys.stderr)
    phrase = f"{command} {packet['number']} {packet['patch_sha256'][:12]}"
    if command == "approve" and packet.get("commit"):
        phrase = f"publish {packet['number']} {packet['target']['head_branch']} {packet['commit']['sha']}"
        print("This grants one LIVE update of the displayed PR branch to this commit.", file=sys.stderr)
    elif command == "approve":
        print("This decision is local and applies only to a dry run.", file=sys.stderr)
    print(f"Type '{phrase}' to confirm  ", end="", flush=True, file=sys.stderr)
    if sys.stdin.readline().rstrip("\n") != phrase:
        raise RuntimeError("Confirmation did not match. No decision recorded.")


def preview(state, packet, decision):
    gate = status(packet, decision)
    if gate != "approved":
        raise RuntimeError(f"Human approval required for this exact patch ({gate})")
    update = None
    if packet["delivery"] == "patch_only":
        steps = ["Prepare the verified patch for handoff to the fork maintainer. No branch update."]
    else:
        update = dict(
            repository=packet["target"]["head_repository"],
            ref="refs/heads/" + packet["target"]["head_branch"],
            expected_head_sha=packet["head_sha"],
        )
        if packet.get("commit"):
            update["commit_sha"] = packet["commit"]["sha"]
        steps = [
            "Prepare the listed files as one patch on the pinned PR head.",
            "After manual commit and permission checks, update the existing PR source branch only if the head still matches.",
            "Wait for fresh CI and any outstanding GitHub reviews.",
        ]
    result = dict(
        number=state["number"],
        status="preview",
        dry_run=True,
        published=False,
        proposed_update=update,
        packet=packet,
        approval={k: decision[k] for k in ("operator", "recorded_at", "reason", "report")},
        approval_sha256=state["human_decision"]["sha256"],
        steps=steps,
        created_at=claims.now().isoformat(timespec="seconds"),
    )
    archive(packet, "preview", result)
    return result


def publish_once(state, packet, decision):
    """Caller holds the claim lock. Persist a receipt before crossing the remote write boundary."""
    if (
        not decision
        or decision.get("scope") != "publish"
        or status(packet, decision) != "approved"
        or packet["delivery"] != "pr_branch"
        or state.get("recovery", {}).get("dry_run")
        or state.get("publication")
    ):
        raise RuntimeError("An unused live approval for this exact commit and destination is required")
    delivery.check_remote()
    claims.check_owner(state, packet["number"], packet["owner"])
    directory = claims.claim_directory(packet["number"])
    receipt = dict(
        number=packet["number"],
        status="unconfirmed",
        published=None,
        dry_run=False,
        packet=packet,
        commit_sha=packet["commit"]["sha"],
        approval=state.pop("human_decision"),
        started_at=claims.now().isoformat(timespec="seconds"),
    )
    state["status"] = "publication_unconfirmed"
    state["publication"] = archive(packet, "intent", receipt)
    # A crash, timeout or lost response cannot make the approval reusable.
    claims.save_json(directory / "claim.json", state)
    claims.save_json(directory / "publication.json", state["publication"])
    try:
        delivery.push(packet, receipt["commit_sha"])
    except (RuntimeError, OSError, subprocess.TimeoutExpired) as exc:
        receipt["error"] = clean(str(exc))
    else:
        receipt.update(status="published", published=True)
        state["status"] = "published"
    receipt.update(intent=state["publication"], finished_at=claims.now().isoformat(timespec="seconds"))
    try:
        state["publication"] = archive(packet, "publication", receipt)
        claims.save_json(directory / "publication.json", state["publication"])
    except OSError:
        receipt["error"] = "Could not save the final receipt. Check the pinned head with factory monitor."
    return receipt


def execute(command, number, owner, *, dry_run=False, reason="", live=False, commit=None, simulation=False):
    if simulation and (live or commit is not None):
        raise RuntimeError("Simulation claims are limited to publication previews")
    if command == "publish":
        if not isinstance(dry_run, bool) or not isinstance(live, bool) or dry_run == live:
            raise RuntimeError("Choose exactly one of --dry-run or --execute")
        if live and not commit:
            raise RuntimeError("--execute requires the approved commit SHA")
    elif live or (commit is not None and command != "approve"):
        raise ValueError("Unexpected publication arguments")
    with claims.owned(number, owner, simulation=simulation) as state:
        previous = latest(state)
        ref = state.get("human_decision")
        if live and (
            not previous
            or previous.get("scope") != "publish"
            or previous.get("decision") != "approved"
            or previous["packet"].get("commit", {}).get("sha") != commit
        ):
            raise RuntimeError("Live approval is required for the specified commit")
        if command in {"approval", "publish"} and not commit and previous and previous["scope"] == "publish":
            commit = previous["packet"]["commit"]["sha"]
        if command == "revoke":
            # Withdrawal must remain possible when GitHub is unavailable or the tree has changed.
            if not previous or previous["decision"] != "approved":
                raise RuntimeError("There is no active approval to revoke")
            packet, diff = dict(previous["packet"]), None
            packet.pop("commit", None)
        else:
            packet, diff = inspect(state, commit)
        if command == "approval":
            return dict(
                number=number,
                status=status(packet, previous),
                packet=packet,
                diff=diff,
                decision={k: v for k, v in previous.items() if k != "packet"} if previous else None,
            )
        if command == "publish":
            if live:
                return publish_once(state, packet, previous)
            return preview(state, packet, previous)
        if command not in DECISIONS:
            raise ValueError("Unknown approval command")
        run = state["artifacts"]

    # Never hold a worker's lock while a human reads a diff. Recheck both the
    # reviewed evidence and the prior decision after reacquiring the same lease.
    confirm(command, packet, diff, previous)
    with claims.owned(number, owner, expected_run=run, simulation=simulation) as state:
        if ref != state.get("human_decision") or latest(state) != previous:
            raise RuntimeError("Another human decision was recorded during confirmation")
        if command != "revoke" and inspect(state, commit) != (packet, diff):
            raise RuntimeError("Approval inputs changed during confirmation")
        decision = dict(
            number=number,
            decision=DECISIONS[command],
            scope="publish" if commit else "dry_run_only",
            operator=pwd.getpwuid(os.geteuid()).pw_name,
            recorded_at=claims.now().isoformat(timespec="seconds"),
            reason=clean(reason, 500),
            previous=ref,
            packet=packet,
        )
        state["human_decision"] = archive(packet, "decision", decision)
        return dict(decision, status=decision["decision"])


def monitor_target(number, owner, *, dry_run):
    """A published head outlives the repair lease. Never infer it from the latest PR tip."""
    with claims.locked(number) as state:
        if dry_run:
            claims.check_owner(state, number, owner)
            if not state.get("target"):
                raise RuntimeError("No pinned PR destination for a dry-run observation")
            return state, state["head_sha"], None
        path = claims.claim_directory(number) / "publication.json"
        if not path.is_file():
            raise RuntimeError("No publication receipt. Use --dry-run to inspect the existing PR head.")
        receipt = claims.read_record(json.loads(path.read_text()), "Publication")
        packet = receipt["packet"]
        if (
            packet["owner"] != owner
            or packet["number"] != number
            or receipt["dry_run"] is not False
            or packet["commit"]["sha"] != receipt["commit_sha"]
        ):
            raise RuntimeError("Publication receipt does not match the requested owner, PR or commit")
        return packet, receipt["commit_sha"], receipt["report"]


def workflow(args):
    dry_run = getattr(args, "dry_run", False)
    automatic = getattr(args, "auto_repair", False)
    if args.command == "monitor":
        tree = getattr(args, "worktree", None)
        if dry_run and (automatic or tree):
            packet = recovery.simulation_target(args.number, args.owner)
            expected, source = packet["head_sha"], None
            if tree:
                packet["inspection_tree"] = claims.check_tree(tree, expected)
        else:
            packet, expected, source = monitor_target(args.number, args.owner, dry_run=dry_run)
        result = None
    else:
        result = execute(
            args.command,
            args.number,
            args.owner,
            dry_run=dry_run,
            reason=getattr(args, "reason", ""),
            live=getattr(args, "execute", False),
            commit=getattr(args, "commit", None),
            simulation=getattr(args, "simulation", False),
        )
        if args.command != "publish":
            return result, True
        if not dry_run and result["published"] is not True:
            return result, False
        if dry_run and not (args.monitor or args.watch or automatic):
            return result, True
        packet = result["packet"]
        expected = packet["head_sha"] if dry_run else result["commit_sha"]
        source = result["report"]
    try:
        ci = monitoring.run(
            packet,
            expected,
            dry_run=dry_run,
            # A push can return before GitHub has even registered the new checks.
            watch=args.watch or (automatic and not dry_run and args.command == "publish"),
            interval=args.interval_seconds,
            timeout=args.timeout_seconds,
            source_report=source,
            settle=automatic,
        )
    except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
        if result is None:
            raise
        result["error"] = "Could not record CI observations. " + clean(str(exc))
        return result, False
    ok = ci["status"] == "passed" or (dry_run and ci["status"] in {"pending", "failed", "no_checks", "incomplete"})
    if result is None:
        result = dict(ci)
    else:
        result["ci"] = ci
    if automatic:
        followup = recovery.run(args, packet, ci)
        result["recovery"] = followup
        ok = ok and followup["status"] in {"not_triggered", "not_reproduced", "ready_for_review"}
    return result, ok and not result.get("error")


def render(result):
    if "expected_sha" in result:
        text = monitoring.render(result)
        return text + "\n" + recovery.render(result["recovery"]) if "recovery" in result else text
    lines = [f"#{result['number']}  {result['status']}"]
    if "diff" in result:
        lines.extend([describe(result["packet"]), printable_diff(result["diff"])])
        if result["decision"]:
            decision = result["decision"]
            lines.append(f"Decision scope  {decision['scope']}")
            lines.append(f"Decision by {clean(decision['operator'])}  {clean(decision['reason'])}")
            lines.append(f"Record  {clean(decision['report'])}")
    elif result.get("dry_run"):
        lines.append("Dry run only. Nothing published.")
        lines.append(describe(result["packet"]))
        if result["proposed_update"]:
            lines.append("Proposed ref  " + clean(result["proposed_update"]["ref"]))
        lines.append(f"Approved by {clean(result['approval']['operator'])} at {result['approval']['recorded_at']}")
        lines.extend(result["steps"])
    if result.get("commit_sha"):
        lines.append(f"Publication commit  {result['commit_sha']}")
    if result.get("scope"):
        lines.append(f"Decision scope  {result['scope']}")
    if result.get("error"):
        lines.append(clean(result["error"]))
    if result.get("ci"):
        lines.append(monitoring.render(result["ci"]))
    if result.get("recovery"):
        lines.append(recovery.render(result["recovery"]))
    if result.get("report"):
        lines.append(f"Report  {clean(result['report'])}")
    return "\n".join(lines)
