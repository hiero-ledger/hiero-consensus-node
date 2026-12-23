# SPDX-License-Identifier: Apache-2.0
"""CLI, queue snapshots and daily Markdown reports."""

import argparse
import getpass
import json
import os
import re
import subprocess
import sys
import tempfile
import time
from pathlib import Path

from . import claims, feedback, github, monitoring, readiness
from .diagnostics import family, recurring
from .triage import clean, snapshot, work_order

DEFAULT_DIR = claims.OUTPUT
GATES = {
    "approval": "inspect the verified patch and its current human decision",
    "approve": "interactively approve a dry run or a specific existing commit",
    "reject": "interactively reject the patch",
    "revoke": "withdraw an existing local approval",
    "publish": "preview an approved patch or publish one explicitly approved commit",
    "monitor": "inspect or watch CI for the recorded publication",
}


def describe(order):
    kinds = [action["kind"] for action in order["actions"]]
    return ", ".join(kinds + order["blockers"]) or "no findings"


def findings(records):
    for item in records:
        attributes = [f"{key}={clean(str(value))}" for key, value in item.items() if key != "class"]
        yield f"    {clean(item['class']).split('.')[-1]}  " + "  ".join(attributes)


def diagnosis(order):
    priority = order["priority"] or ("Waiting" if order["blockers"] else "No action")
    lines = [
        f"#{order['number']} {order['title']}",
        order["url"],
        f"Head {order['head_sha']} into {clean(order['base'])}",
        f"{priority}  {describe(order)}",
    ]
    for check in order["failed_checks"]:
        detail = " / ".join(check["steps"]) or check["result"]
        lines.append(f"  [{check['category']}] {check['name']} — {detail}")
        if check["url"]:
            lines.append(f"    {clean(check['url'])}")
        for key in ("gradle_tasks", "format_files", "failing_tests"):
            for hint in check.get(key, []):
                lines.append(f"    {hint}")
        lines.extend(findings(check.get("diagnostics", [])))
        if check.get("logs"):
            lines.append("    Log unavailable")
    for thread in order["review_threads"]:
        location = thread["path"] + (f":{thread['line']}" if thread["line"] else "")
        lines.append(f"  [review] {location}  {thread['excerpt']}")
        if thread["url"]:
            lines.append(f"    {clean(thread['url'])}")
    for action in order["actions"]:
        lines.append(f"  → {action['next_step']}")
    if order.get("merge_readiness"):
        lines.append(readiness.render(order["merge_readiness"]))
    return "\n".join(lines)


def scan_report(prs):
    data = snapshot(prs)
    assessments = (readiness.assess(pr, monitoring.checks(pr)) for pr in prs)
    data["merge_ready"] = [entry for entry in assessments if entry["status"] == "ready"]
    data["summary"]["merge_ready"] = len(data["merge_ready"])
    return data


def summary(data):
    counts = data["summary"]
    return (
        "{scanned} scanned · {actionable} actionable · {waiting} waiting · {no_findings} with no findings"
        " · {merge_ready} ready for human merge review"
    ).format(**counts)


def overview(data):
    lines = [summary(data)]
    for item in data["merge_ready"]:
        lines.append(f"Human merge review  #{item['number']}  {item['head_sha']}  {item['title']}")
    for order in data["queue"]:
        lines.append(f"{order['priority']}  #{order['number']}  {describe(order)}  {order['title']}")
    return "\n".join(lines)


def markdown(data):
    lines = ["# Pull request triage", "", f"Updated {data['generated_at']}", "", summary(data), ""]
    lines.extend(["Run `./factory diagnose PR_NUMBER` to inspect current evidence for a PR.", ""])
    for kind, count in sorted(data["summary"]["categories"].items()):
        lines.append(f"- {kind} — {count}")
    if data["merge_ready"]:
        lines.extend(["", "## Ready for human merge review", ""])
        for item in data["merge_ready"]:
            lines.append(f"- [#{item['number']}]({item['url']}) at `{item['head_sha']}`")
    for key, label in (("queue", "Prioritized work"), ("waiting", "Waiting for checks or maintainers")):
        lines.extend(["", f"## {label}", "", "| PR | Priority | Findings | Title |", "|---|---|---|---|"])
        for order in data[key]:
            number = order["number"]
            link = f"[#{number}](https://github.com/{github.REPO}/pull/{number})"
            title = re.sub(r"([\\|`*_\[\]<>~])", r"\\\1", order["title"])
            lines.append(f"| {link} | {order['priority'] or '—'} | {describe(order)} | {title} |")
    return "\n".join(lines) + "\n"


def save(directory, data):
    directory.mkdir(parents=True, exist_ok=True)
    date = data["generated_at"][:10]
    for name, body in [(f"{date}.md", markdown(data)), ("queue.json", json.dumps(data, indent=2) + "\n")]:
        temp = tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=directory, delete=False)
        try:
            with temp:
                temp.write(body)
            Path(temp.name).replace(directory / name)
        finally:
            Path(temp.name).unlink(missing_ok=True)


def positive(value):
    number = int(value)
    if number < 1:
        raise argparse.ArgumentTypeError("expected a positive integer")
    return number


def arguments():
    parser = argparse.ArgumentParser(
        description=f"PR triage, repair, publication and merge review for {github.REPO}"
    )
    commands = parser.add_subparsers(dest="command", required=True)
    scan = commands.add_parser("scan", help="prioritize open PRs and refresh the local queue and daily report")
    scan.add_argument("--limit", type=positive, help="preview the N most recently updated eligible PRs")
    scan.add_argument("--include-drafts", action="store_true", help="also triage drafts")
    scan.add_argument("--output-dir", type=Path, help="snapshot directory (default build/factory for full scans)")
    scan.add_argument("--watch", action="store_true", help="repeat every 10 minutes until interrupted")
    diagnose = commands.add_parser("diagnose", help="inspect one open PR and its current head")
    source = diagnose.add_mutually_exclusive_group(required=True)
    source.add_argument("number", type=positive, nargs="?", metavar="PR")
    source.add_argument(
        "--job", type=positive, action="append", help="diagnose an Actions job, repeat to compare failures"
    )
    diagnose.add_argument("--no-logs", action="store_true", help="skip individual Actions log downloads")
    claim = commands.add_parser(
        "claim", help="reserve a repair and check out its exact head in a detached worktree"
    )
    target = claim.add_mutually_exclusive_group(required=True)
    target.add_argument("number", type=positive, nargs="?", metavar="PR")
    target.add_argument("--next", action="store_true", help="select the first available supported PR in the queue")
    claim.add_argument("--queue", type=Path, default=DEFAULT_DIR / "queue.json")
    claim.add_argument("--lease-minutes", type=positive, default=120)
    claim.add_argument("--release", action="store_true", help="release your claim without removing the worktree")
    repair = commands.add_parser("repair", help="reproduce and repair a claimed PR locally")
    verify = commands.add_parser("verify", help="validate the exact uncommitted patch")
    review = commands.add_parser("review", help="independently review the verified patch without editing it")
    gates = {
        name: commands.add_parser(name, help=help_text, allow_abbrev=False) for name, help_text in GATES.items()
    }
    ready = commands.add_parser("readiness", help="check merge readiness without merging", allow_abbrev=False)
    ready.set_defaults(dry_run=True, execute=False)
    merge = commands.add_parser(
        "merge", help="preview a merge or interactively confirm one published head", allow_abbrev=False
    )
    merge_mode = merge.add_mutually_exclusive_group(required=True)
    merge_mode.add_argument("--dry-run", action="store_true", help="preview only, never prompt or merge")
    merge_mode.add_argument("--execute", action="store_true", help="request interactive approval for a LIVE merge")
    for sub in (ready, merge):
        sub.add_argument("--head", metavar="SHA", help="pin the full PR head SHA, required for --execute")
    for sub in (ready, merge, gates["monitor"]):
        sub.add_argument("--worktree", type=Path, help="also require a clean detached checkout of this head")
    for sub in (claim, gates["approval"], gates["approve"], gates["reject"], gates["revoke"], gates["publish"]):
        sub.add_argument("--simulation", action="store_true", help="use the isolated dry-run recovery claim")
    for name in ("approve", "reject", "revoke"):
        gates[name].add_argument("--reason", default="", help="optional note for the local decision record")
    gates["approve"].add_argument(
        "--publish-commit", metavar="SHA", dest="commit", help="approve one LIVE update to this existing commit"
    )
    mode = gates["publish"].add_mutually_exclusive_group(required=True)
    mode.add_argument("--dry-run", action="store_true", help="generate a local plan only")
    mode.add_argument("--execute", action="store_true", help="push the explicitly approved commit once")
    gates["publish"].add_argument(
        "--commit", metavar="SHA", help="full human-created commit SHA, required for --execute"
    )
    gates["publish"].add_argument("--monitor", action="store_true", help="include existing-head CI in a dry run")
    gates["monitor"].add_argument("--dry-run", action="store_true", help="observe the pinned pre-publication head")
    for sub in (gates["publish"], gates["monitor"]):
        sub.add_argument(
            "--auto-repair",
            action="store_true",
            help="start one local repair after a settled, supported CI failure",
        )
        sub.add_argument(
            "--ai", action="store_true", help="enable Claude repairs and independent agent review for recovery"
        )
        sub.add_argument(
            "--max-retries",
            type=int,
            choices=range(feedback.MAX_RETRIES + 1),
            help="extra AI proposals for this repair",
        )
        sub.add_argument(
            "--allow-fork-format", action="store_true", help="allow standalone formatting in a dry-run recovery"
        )
        sub.add_argument("--watch", action="store_true", help="poll CI until a terminal result or timeout")
        sub.add_argument("--interval-seconds", type=positive, default=monitoring.INTERVAL)
        sub.add_argument("--timeout-seconds", type=positive, default=monitoring.TIMEOUT)
    batch = commands.add_parser("run", help="process a bounded batch of open PRs locally")
    batch.add_argument("numbers", type=positive, metavar="PR", nargs="*", help="default to the live queue")
    batch.add_argument("--head", metavar="SHA", help="require this exact head for a single named PR")
    batch.add_argument("--limit", type=positive, help="maximum PRs to process (default one or all named PRs)")
    batch.add_argument(
        "--max-retries",
        type=int,
        choices=range(feedback.MAX_RETRIES + 1),
        help=f"extra AI proposals per PR after actionable failures (default {feedback.DEFAULT_RETRIES})",
    )
    batch.add_argument("--lease-minutes", type=positive, default=120)
    batch.add_argument("--watch", action="store_true", help="repeat bounded batches every ten minutes")
    batch.add_argument(
        "--dry-run", action="store_true", help="preview candidates without checking out or building"
    )
    batch.add_argument(
        "--allow-fork-format", action="store_true", help="allow standalone Java formatting for named fork PRs only"
    )
    test = commands.add_parser("test", help="select and run focused tests in a clean test claim")
    test.add_argument("--plan", action="store_true", help="save the test plan without running Gradle")
    for sub in (claim, repair, review, batch):
        sub.add_argument(
            "--ai", action="store_true", help="opt into isolated Claude repair and independent agent review"
        )
    for sub in (repair, verify, test, review, ready, merge, *gates.values()):
        sub.add_argument("number", type=positive, metavar="PR")
    for sub in (claim, repair, verify, test, review, batch, ready, merge, *gates.values()):
        sub.add_argument("--owner", default=os.getenv("FACTORY_OWNER") or getpass.getuser())
    for sub in (scan, diagnose, claim, repair, verify, test, review, batch, ready, merge, *gates.values()):
        sub.add_argument("--json", action="store_true", help="print machine-readable JSON")
    args = parser.parse_args()
    if args.command == "claim" and args.simulation and not args.release:
        parser.error("--simulation is only for releasing a simulated claim")
    if args.command in {"publish", "monitor"}:
        if not args.auto_repair and (args.ai or args.allow_fork_format or args.max_retries is not None):
            parser.error("repair options require --auto-repair")
        if args.max_retries is not None and not args.ai:
            parser.error("--max-retries requires --ai")
        if args.allow_fork_format and not args.dry_run:
            parser.error("fork formatting is only available in a dry run")
    if getattr(args, "simulation", False) and (
        getattr(args, "execute", False) or getattr(args, "commit", None) or getattr(args, "auto_repair", False)
    ):
        parser.error("simulation claims cannot publish, authorize a commit or start another recovery")
    if args.command == "publish" and args.execute and not args.commit:
        parser.error("--execute requires --commit SHA")
    if args.command == "merge" and args.execute and not args.head:
        parser.error("--execute requires --head SHA")
    if args.command == "monitor" and args.worktree and (not args.dry_run or args.auto_repair):
        parser.error("monitor --worktree requires --dry-run without --auto-repair")
    if args.command == "scan" and args.watch and (args.limit or args.json):
        parser.error("--watch requires a full scan with text output")
    if args.command == "diagnose" and args.job and args.no_logs:
        parser.error("--job needs access to job logs")
    if args.command == "claim" and args.release and not args.number:
        parser.error("--release requires a PR number")
    if args.command == "claim" and args.release and args.ai:
        parser.error("--release does not use --ai")
    if args.command == "run" and args.max_retries is not None and not args.ai:
        parser.error("--max-retries requires --ai")
    if (
        args.command == "run"
        and args.head is not None
        and (len(args.numbers) != 1 or args.watch or not readiness.SHA.fullmatch(args.head))
    ):
        parser.error("--head requires a single PR and a full lowercase SHA without --watch")
    if args.command == "run" and args.allow_fork_format and not args.numbers:
        parser.error("--allow-fork-format requires specific PR numbers")
    if args.command == "run" and args.watch and (args.json or args.dry_run or args.allow_fork_format):
        parser.error("--watch processes trusted PRs with text output only")
    return args


def test_summary(report):
    lines = [f"#{report['number']} local tests {report['status']} at {report['head_sha']}", "CI evidence"]
    for check in report["ci"]:
        lines.extend(findings(check.get("diagnostics", [])))
    for item in report["recurring"]:
        lines.append(f"Repeated in {len(item['jobs'])} CI jobs  {item['class']}  {item['symptom']}")
    for group in report["groups"]:
        lines.append(f"{group['family']}  {group['task']}")
        for suite, reasons in group["classes"].items():
            lines.append(f"  {suite} ({', '.join(reasons)})")
    for name in report["unresolved"]:
        lines.append(f"Unresolved  {clean(name)}")
    for result in report["results"]:
        lines.append("{task}  {status}  {executed} executed, {failed} failed, {skipped} skipped".format(**result))
        lines.extend(findings(result["diagnostics"]))
        if result["status"] != "passed":
            lines.append(f"  Log  {result['log']}")
    if report.get("report"):
        lines.append(f"Report  {report['report']}")
    return "\n".join(lines)


def run(args):
    if args.command in {"readiness", "merge"}:
        from . import merging

        try:
            result = merging.workflow(args)
        except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
            if not args.json:
                raise
            print(
                json.dumps(
                    dict(
                        number=args.number,
                        status="blocked",
                        merged=False,
                        dry_run=args.dry_run,
                        error=clean(str(exc)),
                    )
                )
            )
            return 1
        print(json.dumps(result, indent=2) if args.json else merging.render(result))
        return 0 if result["status"] in {"ready", "merged"} and not result.get("error") else 1

    if args.command in GATES:
        from . import publishing

        try:
            result, success = publishing.workflow(args)
        except (RuntimeError, OSError, ValueError, subprocess.TimeoutExpired) as exc:
            if not args.json:
                raise
            print(json.dumps(dict(number=args.number, status="blocked", published=False, error=clean(str(exc)))))
            return 1
        print(json.dumps(result, indent=2) if args.json else publishing.render(result))
        return 0 if success else 1

    if args.command in {"run", "review"}:
        from . import processing

        if args.command == "review":
            report = processing.review(args.number, args.owner, ai=args.ai)
            success = report["verdict"] == "passed"
            rows = [dict(report, status=report["verdict"], stage="review")]
        else:
            report = processing.run(args)
            success = report["status"] == "complete"
            rows = report["results"]
        if args.json:
            print(json.dumps(report, indent=2))
        else:
            if not rows:
                print("No eligible work")
            for row in rows:
                print(f"#{row['number']}  {row['stage']}  {row['status']}")
                for attempt in row.get("attempts", []):
                    source = attempt.get("feedback", {}).get("source", "")
                    print(f"  Attempt {attempt['attempt']}  {attempt['status']}  {source}".rstrip())
                if row.get("agent"):
                    print(f"  Agent {row['agent']['decision']}  {clean(row['agent']['summary'])}")
                elif row.get("agent_decision"):
                    print(f"  Agent {row['agent_decision']}")
                for key in (
                    "reason",
                    "error",
                    "stop_reason",
                    "worktree",
                    "proposal",
                    "patch",
                    "test_report",
                    "review",
                ):
                    if row.get(key):
                        print(f"  {clean(row[key])}")
                for finding in row.get("findings", []):
                    print("  " + clean(finding.get("path", "") + " " + finding["reason"]))
                if row.get("human_approval") == "pending":
                    print(f"  Human approval pending. Inspect with ./factory approval {row['number']}")
            if report.get("report"):
                print(f"Report  {report['report']}")
        return 0 if success else 1

    if args.command == "test":
        from . import testing

        report = testing.execute(args.number, args.owner, args.plan)
        print(json.dumps(report, indent=2) if args.json else test_summary(report))
        return 0 if report["status"] in {"planned", "passed"} else 1

    if args.command in {"claim", "repair", "verify"}:
        if args.command == "claim":
            if args.release:
                state = claims.release(args.number, args.owner, simulation=args.simulation)
            else:
                state = claims.claim(args.number, args.owner, args.lease_minutes, args.queue, ai=args.ai)
        else:
            from .repair import execute

            state = execute(args.command, args.number, args.owner, ai=getattr(args, "ai", False))
        if args.json:
            print(json.dumps(state, indent=2))
        else:
            print(f"#{state['number']} {state['status']} ({state['kind']}) at {state['head_sha']}")
            print(f"Worktree  {state['worktree']}\nArtifacts {state['artifacts']}")
            if state["status"] != "released":
                print(f"Owner     {state['owner']} until {state['expires_at']}")
            if state.get("patch"):
                print(f"Patch     {state['patch']}")
            if state.get("proposal"):
                print(f"Proposal  {state['proposal']}")
            if state.get("verification"):
                print(f"Report    {state['verification']}")
        return
    if args.command == "diagnose":
        if args.job:
            jobs = [github.job_evidence(job) for job in dict.fromkeys(args.job)]
            matches = recurring(jobs)
            if args.json:
                print(json.dumps({"jobs": jobs, "recurring": matches}, indent=2))
            else:
                for job in jobs:
                    print(f"Job {job['job_id']}  {job['conclusion']}  {clean(job['url'])}")
                    if job.get("logs"):
                        print("    Log unavailable")
                    for task in job.get("gradle_tasks", []):
                        print(f"    {family(task)}  {task}")
                    for line in findings(job.get("diagnostics", [])):
                        print(line)
                for match in matches:
                    print(f"Repeated in {len(match['jobs'])} jobs  {match['class']}  {match['symptom']}")
            return
        pr = github.single_pr(args.number)
        order = work_order(pr, logs=not args.no_logs)
        order["merge_readiness"] = readiness.assess(pr, monitoring.checks(pr))
        print(json.dumps(order, indent=2) if args.json else diagnosis(order))
        return
    data = scan_report(github.open_prs(args.limit, args.include_drafts))
    if args.output_dir or not args.limit:
        directory = args.output_dir or DEFAULT_DIR
        save(directory, data)
        print(f"Saved queue and daily report in {directory}", file=sys.stderr)
    print(json.dumps(data, indent=2) if args.json else overview(data), flush=True)


def main():
    args = arguments()
    watch = args.command in {"scan", "run"} and args.watch
    try:
        while True:
            started = time.monotonic()
            try:
                code = run(args)
            except (RuntimeError, OSError, subprocess.TimeoutExpired, ValueError) as exc:
                print(f"factory: {clean(str(exc))}", file=sys.stderr)
                if not watch:
                    return 1
            if not watch:
                return code or 0
            sys.stdout.flush()
            time.sleep(max(0, 600 - (time.monotonic() - started)))
    except KeyboardInterrupt:
        return 130
