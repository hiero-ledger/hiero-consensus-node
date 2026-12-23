# SPDX-License-Identifier: Apache-2.0
"""Bounded local queue processing and independent review of verified patches."""

import hashlib
import json
import os
import subprocess
import sys
from pathlib import Path
from uuid import uuid4

from . import agents, claims, feedback, github, repair, testing
from .triage import clean, snapshot, work_order


def review(number, owner, expected_run=None, *, ai=False, simulation=False):
    with claims.owned(number, owner, expected_run, simulation=simulation) as state:
        if state["status"] != "verified" or not state.get("patch_sha256"):
            raise RuntimeError("Review requires a verified patch. Run factory verify first.")
        state.pop("review", None)
        state.pop("review_verdict", None)
        state.pop("human_decision", None)
        tree = Path(state["worktree"])
        directory = Path(state.get("attempt_dir", state["artifacts"]))
        verification = (directory / "verification.json").read_bytes()

        def check_inputs():
            claims.check_live(state)
            patch = (directory / "repair.patch").read_bytes()
            if (
                sorted(repair.inspect_tree(state)) != state["files"]
                or hashlib.sha256(patch).hexdigest() != state["patch_sha256"]
                or repair.diff(tree) != patch
                or (directory / "verification.json").read_bytes() != verification
                or (
                    "verification_sha256" in state
                    and hashlib.sha256(verification).hexdigest() != state["verification_sha256"]
                )
            ):
                raise RuntimeError("Patch or report changed since verification")

        check_inputs()
        request = {
            key: state[key]
            for key in ("number", "head_sha", "base_sha", "kind", "worktree", "artifacts", "patch_sha256")
        }
        request["artifacts"] = str(directory)
        request["source_only"] = state.get("source_only", False)
        request["ai"] = state.get("ai", False)
        request["preflight_thread"] = state.get("preflight_thread")
        # Send only identifiers and paths. The reviewer reads Git and verification evidence itself.
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).with_name("reviewer.py"))],
            input=json.dumps(request),
            text=True,
            capture_output=True,
            timeout=120,
            cwd=directory,
            env={k: os.environ[k] for k in ("HOME", "PATH", "LANG") if k in os.environ},
        )
        if result.returncode:
            raise RuntimeError("Independent review could not complete: " + clean(result.stderr[-250:]))
        report = json.loads(result.stdout)
        if (
            not isinstance(report, dict)
            or not isinstance(report.get("findings"), list)
            or report.get("verdict") != ("changes_requested" if report["findings"] else "passed")
            or any(report.get(k) != state[k] for k in ("number", "head_sha", "patch_sha256", "files"))
        ):
            raise RuntimeError("Invalid independent review response")
        check_inputs()
        if ai or state.get("ai"):
            from .ai import critique

            report["rules_verdict"] = report["verdict"]
            if report["verdict"] == "passed":
                checks = {key: report[key] for key in ("verification_tasks", "tests_executed", "source_only")}
                verified = json.loads(verification)
                checks.update(
                    diff_check=True,
                    passed=verified["passed"],
                    scope=verified.get("scope", "Gradle verification"),
                    tests=[
                        {k: r.get(k) for k in ("task", "executed", "skipped", "failed", "status")}
                        for r in verified.get("tests", [])
                    ],
                )
                report["checks"] = checks
                agent = critique(state, repair.diff(tree), "final", checks)
                check_inputs()
                report["agent"] = agent
                report["findings"].extend(agent["findings"])
                if agent["decision"] != "approve":
                    report["verdict"] = "changes_requested"
                    if state.get("ai") and (info := feedback.agent(agent, state["locations"])):
                        report["feedback"] = info
        path = directory / "review.json"
        if path.exists():
            path = directory / f"review-{uuid4().hex[:12]}.json"
        report.update(report=str(path), reviewed_at=claims.now().isoformat(timespec="seconds"))
        report["verification_sha256"] = hashlib.sha256(verification).hexdigest()
        if report["verdict"] == "passed":
            report["human_approval"] = "pending"
        claims.save_json(path, report)
        state.update(
            review=str(path),
            review_verdict=report["verdict"],
            review_sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
        )
        return report


def candidates(numbers, ai=False):
    if numbers:
        for number in dict.fromkeys(numbers):
            try:
                yield work_order(github.single_pr(number))
            except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
                yield {
                    "number": number,
                    "error": clean(str(exc)),
                    "status": "skipped" if isinstance(exc, github.NotOpen) else "error",
                }
    else:
        for order in snapshot(github.open_prs())["queue"]:
            if any(a["kind"] in claims.SUPPORTED for a in order["actions"]) or (
                ai and claims.review_target(order)
            ):
                yield order


def dispatch(order, item, args, checkpoint):
    number = order["number"]
    if getattr(args, "head", None) and order["head_sha"] != args.head:
        raise RuntimeError("Requested PR head changed. Inspect the new revision before running again.")
    kind = claims.automation_kind(order, args.ai)
    source_only = order["fork"] is True
    if order["draft"] or (
        order["fork"] is not False
        and not (source_only and args.numbers and args.allow_fork_format and kind == "formatting")
    ):
        raise claims.Unavailable("Draft or fork outside the requested scope")
    item.update(
        kind=kind,
        ai=args.ai,
        head_sha=order["head_sha"],
        source_only=source_only,
        blockers=order["blockers"],
        actions=[a["kind"] for a in order["actions"]],
    )
    if args.dry_run:
        path = claims.claim_directory(number) / "claim.json"
        if path.exists():
            claims.check_available(json.loads(path.read_text()), order["head_sha"], True)
        item.update(status="candidate", stage="preview")
        return
    recovery = getattr(args, "recovery", None)
    if recovery:
        if number != recovery["number"] or kind != recovery["kind"] or order["head_sha"] != recovery["head_sha"]:
            raise claims.Unavailable("Monitored head or failure changed before recovery")
        item["trigger"] = recovery
    item["stage"] = "claim"
    checkpoint()
    state = claims.acquire(
        number,
        args.owner,
        args.lease_minutes,
        order["head_sha"],
        automatic=kind,
        source_only=source_only,
        ai=args.ai,
        **({"recovery": recovery} if recovery else {}),
    )
    directory = state["artifacts"]
    item.update(worktree=state["worktree"], artifacts=directory, jobs=state["jobs"])
    if kind == "tests":
        item["stage"] = "test"
        checkpoint()
        report = testing.execute(
            number, args.owner, expected_run=directory, simulation=bool(recovery and recovery["dry_run"])
        )
        item.update(
            test_report=report["report"],
            executed=sum(r["executed"] for r in report["results"]),
            status="not_reproduced" if report["status"] == "passed" else "tests_" + report["status"],
        )
        if not args.ai or report["status"] != "failed":
            return
        item["status"] = "running"
    process_repairs(item, args, checkpoint)


def retry_budget(args):
    retries = getattr(args, "max_retries", None)
    if not args.ai:
        return 0
    return feedback.DEFAULT_RETRIES if retries is None else retries


def process_repairs(item, args, checkpoint):
    budget = retry_budget(args)
    item["attempts"] = []
    for index in range(budget + 1):
        attempt = dict(attempt=index + 1)
        if args.ai:
            attempt["artifacts"] = str(Path(item["artifacts"]) / f"attempt-{index + 1}")
        item["attempts"].append(attempt)
        run_attempt(item, attempt, args.owner, checkpoint)
        if not args.ai or not attempt.get("feedback"):
            return
        if item["kind"] == "formatting":
            item["stop_reason"] = "Only the exact formatter output is allowed"
            return
        if index == budget:
            item["stop_reason"] = "Retry budget exhausted"
            return
        checkpoint()


def run_attempt(item, attempt, owner, checkpoint):
    """Keep the latest outcome at the top level and preserve every attempt in order."""

    def record(**values):
        attempt.update(values)
        item.update(values)

    number, directory = item["number"], item["artifacts"]
    retry = attempt["attempt"] > 1
    kwargs = dict(expected_patch=item["patch_sha256"]) if retry else {}
    context = dict(expected_run=directory)
    if item.get("trigger", {}).get("dry_run"):
        context["simulation"] = True
    for key in (
        "verification",
        "review",
        "findings",
        "agent_decision",
        "reason",
        "proposal",
        "patch",
        "patch_sha256",
    ):
        item.pop(key, None)
    record(stage="retry" if retry else "repair", status="running")
    checkpoint()
    state = repair.execute(item["stage"], number, owner, **context, **kwargs)
    record(patch=state["patch"], patch_sha256=state["patch_sha256"], stage="verify")
    if state.get("proposal"):
        record(proposal=state["proposal"])
    checkpoint()
    try:
        state = repair.execute("verify", number, owner, **context)
    except feedback.Correctable as exc:
        attempt["feedback"] = exc.feedback
        record(
            status="verification_failed",
            reason=clean(str(exc)),
            verification=str(Path(state.get("attempt_dir", directory)) / "verification.json"),
        )
        return
    record(stage="review", verification=state["verification"])
    checkpoint()
    report = review(number, owner, **context)
    if "agent" in report:
        record(agent_decision=report["agent"]["decision"])
    if report["verdict"] == "changes_requested" and report.get("feedback"):
        attempt["feedback"] = report["feedback"]
    if report["verdict"] == "passed":
        record(human_approval="pending")
    record(
        review=report["report"],
        findings=report["findings"],
        status="ready_for_review" if report["verdict"] == "passed" else "changes_requested",
    )


def finish_attempt(item):
    if item.get("attempts") and item["attempts"][-1]["status"] == "running":
        item["attempts"][-1].update({key: item[key] for key in ("status", "reason", "error") if key in item})


def run(args):
    limit = args.limit or len(args.numbers) or 1
    batch = dict(
        repository=github.REPO,
        owner=args.owner,
        limit=limit,
        max_retries=retry_budget(args),
        dry_run=args.dry_run,
        started_at=claims.now().isoformat(timespec="seconds"),
        results=[],
        status="running",
    )
    if getattr(args, "recovery", None):
        batch.update(source="ci_recovery", simulation=args.recovery["dry_run"])
    if not args.dry_run:
        directory = claims.OUTPUT / "batches" / uuid4().hex
        directory.mkdir(mode=0o700, parents=True)
        batch["report"] = str(directory / "report.json")

    def checkpoint():
        if not args.dry_run:
            claims.save_json(Path(batch["report"]), batch)

    checkpoint()
    processed = 0
    try:
        for order in candidates(args.numbers, args.ai):
            item = dict(number=order["number"], stage="diagnose", status="running")
            batch["results"].append(item)
            if "error" in order:
                item.update(order)
            else:
                try:
                    dispatch(order, item, args, checkpoint)
                except repair.NotReproduced as exc:
                    item.update(status="not_reproduced", reason=clean(str(exc)))
                except feedback.NoProgress as exc:
                    item.update(status="no_progress", reason=clean(str(exc)))
                except agents.Abstained as exc:
                    item.update(status="abstained", reason=clean(str(exc)))
                except (claims.Unavailable, github.NotOpen) as exc:
                    item.update(status="stopped" if "worktree" in item else "skipped", reason=clean(str(exc)))
                except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
                    item.update(status="error", error=clean(str(exc)))
                finish_attempt(item)
            checkpoint()
            if item["status"] != "skipped":
                processed += 1
                if processed >= limit:
                    break
        failures = [
            r
            for r in batch["results"]
            if r["status"] not in {"candidate", "skipped", "ready_for_review", "not_reproduced"}
        ]
        batch["status"] = "needs_attention" if failures else "complete"
    except KeyboardInterrupt:
        batch["status"] = "interrupted"
        if batch["results"] and batch["results"][-1]["status"] == "running":
            batch["results"][-1]["status"] = "interrupted"
            finish_attempt(batch["results"][-1])
        raise
    except Exception:
        batch["status"] = "error"
        raise
    finally:
        batch.update(finished_at=claims.now().isoformat(timespec="seconds"), processed=processed)
        checkpoint()
    return batch
