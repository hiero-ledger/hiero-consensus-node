# SPDX-License-Identifier: Apache-2.0
"""Offline regression cases based on PRs in hiero-ledger/hiero-consensus-node."""

import io
import json
import subprocess
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

from tools.factory import cli, github, triage


def page(nodes, after=None):
    return {"nodes": nodes, "pageInfo": {"hasNextPage": bool(after), "endCursor": after}}


def check(name, job=1, result="FAILURE", workflow=600, steps=()):
    return {
        "id": f"check-{job}",
        "databaseId": job,
        "status": "COMPLETED",
        "name": name,
        "conclusion": result,
        "failed_steps": steps,
        "detailsUrl": f"https://github.com/{github.REPO}/actions/runs/42/job/{job}",
        "checkSuite": {
            "app": {"slug": "github-actions"},
            "workflowRun": {
                "databaseId": job,
                "workflow": {"databaseId": workflow, "name": str(workflow)},
            },
        },
    }


def pr(number=1, checks=(), **kwargs):
    return {
        "id": f"pr-{number}",
        "title": "test",
        "number": number,
        "state": "OPEN",
        "author": None,
        "updatedAt": "2026-12-18T22:00:00Z",
        "headRefOid": "a" * 40,
        "url": f"https://github.com/{github.REPO}/pull/{number}",
        "baseRefName": "main",
        "isDraft": False,
        "isCrossRepository": False,
        "mergeable": "MERGEABLE",
        "reviewDecision": None,
        "checks": checks,
        "threads": [],
        "commits": page([{"commit": {"oid": "a" * 40, "statusCheckRollup": None}}]),
        "reviewThreads": page([]),
        **kwargs,
    }


class GitHubTests(unittest.TestCase):
    def test_old_failure_does_not_hide_success_or_separate_workflow(self):
        runs = [
            check("Assignee Check", 3, "SUCCESS", 601),
            check("Assignee Check", 1, workflow=601),
            check("Assignee Check", 2, workflow=602),
            {"context": "codecov/patch", "state": "ERROR", "createdAt": "2026-01-01"},
            {"context": "codecov/patch", "state": "SUCCESS", "createdAt": "2026-01-02"},
        ]
        self.assertEqual(github.latest_checks(runs), [runs[0], runs[2], runs[4]])

    @patch.object(github, "graphql")
    def test_paginate_prs_checks_and_threads(self, query):
        first = pr(1, reviewThreads=page([{"isResolved": True}], "more-threads"))
        first["commits"]["nodes"][0]["commit"]["statusCheckRollup"] = {
            "id": "rollup",
            "contexts": page([check("old", result="SUCCESS")], "more-checks"),
        }
        thread = {"isResolved": False, "isOutdated": False}
        query.side_effect = [
            {"repository": {"pullRequests": page([pr(2, isDraft=True), first], "more-prs")}},
            {"node": {"contexts": page([check("MATS / Compile and Spotless", 2)])}},
            {"node": {"reviewThreads": page([thread, {"isResolved": False, "isOutdated": True}])}},
            {"repository": {"pullRequests": page([pr(1), pr(3)])}},
            {"nodes": [{"id": "check-2", "steps": page([{"name": "Spotless Check", "conclusion": "FAILURE"}])}]},
        ]
        prs = github.open_prs()
        self.assertEqual([p["number"] for p in prs], [1, 3])
        self.assertEqual(first["threads"], [thread])
        self.assertEqual(first["checks"][1]["failed_steps"], ["Spotless Check"])
        self.assertEqual(query.call_args_list[1].kwargs["after"], "more-checks")
        self.assertEqual(query.call_args_list[2].kwargs["after"], "more-threads")
        self.assertEqual(query.call_args_list[3].kwargs["after"], "more-prs")

    @patch.object(github, "graphql")
    def test_limit_counts_eligible_prs(self, query):
        query.side_effect = [
            {"repository": {"pullRequests": page([pr(1, isDraft=True)], "next")}},
            {"repository": {"pullRequests": page([pr(2)], "later")}},
        ]
        self.assertEqual(github.open_prs(limit=1)[0]["number"], 2)
        self.assertEqual(query.call_count, 2)

    def test_changed_head_rejected(self):
        with self.assertRaisesRegex(RuntimeError, "matching head"):
            github.collect(pr(headRefOid="b" * 40))

    @patch.object(github, "graphql", return_value={"repository": {"pullRequest": pr(state="CLOSED")}})
    def test_closed_pr_rejected(self, _):
        with self.assertRaisesRegex(RuntimeError, "not an open"):
            github.single_pr(1)

    @patch.object(subprocess, "run")
    def test_partial_graphql_response_rejected(self, run):
        run.return_value = subprocess.CompletedProcess([], 0, '{"data":{},"errors":[{"message":"rate limited"}]}')
        with self.assertRaisesRegex(RuntimeError, "rate limited"):
            github.graphql(github.LIST)

    @patch.object(subprocess, "run")
    def test_foreign_log_urls_ignored(self, run):
        self.assertEqual(github.log_hints("https://example.org/actions/runs/123/job/12345"), {})
        run.assert_not_called()

    def test_only_diagnostic_identifiers_are_kept(self):
        log = """2026-12-17T22:42:06.6916514Z Execution failed for task ':spotlessMiscCheck'.
2026-12-17T22:42:06.6918013Z > The following files had format violations:
2026-12-17T22:42:06.6919600Z       hedera-node/configuration/previewnet/application.properties
2026-12-17T22:42:06.6921157Z           @@ -1,5 +1,4 @@
\x1b[31mExampleTest > wrongInput() FAILED\x1b[0m
Some arbitrary sensitive text"""
        self.assertEqual(
            github.parse_hints(log.encode().splitlines()),
            {
                "gradle_tasks": [":spotlessMiscCheck"],
                "format_files": ["hedera-node/configuration/previewnet/application.properties"],
                "failing_tests": ["ExampleTest > wrongInput()"],
            },
        )


class TriageTests(unittest.TestCase):
    def test_mixed_approval_and_spotless(self):
        data = triage.work_order(
            pr(
                28830,
                [
                    check("Codeowners Check"),
                    check("CI Complete"),
                    check("Compile and Spotless Check", steps=["Spotless Check"]),
                ],
            )
        )
        self.assertEqual(data["priority"], "P1")
        self.assertEqual([a["kind"] for a in data["actions"]], ["formatting"])
        self.assertEqual(data["blockers"], ["approval"])
        self.assertEqual(len(data["failed_checks"]), 3)

    def test_priority_and_waiting(self):
        data = triage.snapshot(
            [
                pr(28709, [check("Codeowners Check")]),
                pr(2, [check("Unfamiliar")]),
                pr(3, mergeable="CONFLICTING", reviewDecision="CHANGES_REQUESTED"),
                pr(4, [check("Unit Tests", steps=["Unit Testing"])]),
                pr(5, [check("Unit Tests", result="SUCCESS")]),
                pr(6),
            ]
        )
        self.assertEqual([p["number"] for p in data["queue"]], [4, 3, 2])
        self.assertEqual([p["blockers"] for p in data["waiting"]], [["approval"], ["no-checks"]])
        self.assertEqual(data["summary"]["no_findings"], 1)
        self.assertEqual(data["summary"]["categories"], {"tests": 1, "conflict": 1, "review": 1, "investigate": 1})

    def test_active_thread_is_actionable_without_checks(self):
        thread = {"path": "a.yml", "line": 188, "comments": page([{"url": "review", "bodyText": "a\n\x1bb"}])}
        data = triage.work_order(pr(28171, threads=[thread]))
        self.assertEqual(data["actions"][0]["kind"], "review")
        self.assertEqual(data["review_threads"][0]["excerpt"], "a b")

    def test_classify_failed_step_before_job(self):
        for name, steps, expected in [
            ("Compile and Spotless Check", ["Compile Application Code"], "compile"),
            ("Compile and Spotless Check", [], "investigate"),
            ("Dependency Module Check", ["Gradle Dependency Scopes Check"], "dependency"),
            ("MATS / HAPI Tests", ["Prepare Runner"], "infrastructure"),
            ("MATS / Otter Tests", ["Fast Otter Testing"], "tests"),
        ]:
            with self.subTest(name=name, steps=steps):
                self.assertEqual(triage.classify(name, steps, "FAILURE"), expected)

    @patch.object(github, "log_hints", side_effect=subprocess.TimeoutExpired("gh", 45))
    def test_log_timeout_preserves_diagnosis(self, _):
        failed = triage.work_order(pr(checks=[check("Unit Tests", steps=["Unit Testing"])]), logs=True)[
            "failed_checks"
        ][0]
        self.assertEqual(failed["logs"], "unavailable")
        self.assertEqual(failed["category"], "tests")

    def test_old_and_pending_results_do_not_enter_repair_queue(self):
        pending = check("Unit Tests", steps=["Unit Testing"])
        pending["status"] = "IN_PROGRESS"
        data = triage.snapshot(
            [
                pr(1, [pending]),
                pr(2, [check("Title Check"), check("Auto Unapprove PR")]),
                pr(3, [check("DCO")]),
                pr(4, [check("Codacy", result="ACTION_REQUIRED")]),
                pr(5, [check("Unit Tests", result="CANCELLED")]),
            ]
        )
        self.assertEqual(data["queue"], [])
        self.assertEqual(
            [p["blockers"] for p in data["waiting"]],
            [
                ["pending-ci"],
                ["metadata", "review-automation"],
                ["sign-off"],
                ["manual-action"],
                ["incomplete-ci"],
            ],
        )

    def test_confirmed_steps_before_investigations_and_recent_first(self):
        records = [
            pr(1, [check("HAPI Tests", steps=["HAPI Testing"])]),
            pr(2, [check("Unit Tests")]),
            pr(3, [check("Unit Tests", steps=["Unit Testing"])], updatedAt="2026-12-19T00:00:00Z"),
        ]
        orders = triage.snapshot(records)["queue"]
        self.assertEqual([(p["number"], p["priority"]) for p in orders], [(3, "P1"), (1, "P1"), (2, "P3")])

    def test_hiero_colored_failures(self):
        output = """2026-12-16T01:25:19.0747533Z   \x1b[0K\x1b[39mapp.BlockTest \x1b[31m✘ testWorkerThread()\x1b[31m
  bdd.ValidationTest > logsAndStreamsAreValid() > ledgerA,ledgerB ✘ ledgerB logs (5m)
  bdd.ValidationTest > logsAndStreamsAreValid() > ledgerA,ledgerB ✘ ledgerB streams (5m)
  bdd.TakeoverSuite > some long description ✘ caseA()"""
        hints = github.parse_hints(output.encode().splitlines())
        self.assertEqual(
            hints["failing_tests"],
            [
                "app.BlockTest > testWorkerThread()",
                "bdd.ValidationTest > logsAndStreamsAreValid()",
                "bdd.TakeoverSuite > caseA()",
            ],
        )


class CommandTests(unittest.TestCase):
    def invoke(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with patch("sys.argv", ["factory", *args]), redirect_stdout(out), redirect_stderr(err):
            result = cli.main()
        return result, out.getvalue(), err.getvalue()

    @patch.object(github, "open_prs")
    def test_snapshot_and_daily_report(self, fetch):
        fetch.return_value = [
            pr(2, [check("Codeowners Check")]),
            pr(3, title="x | <img>\ny", mergeable="CONFLICTING"),
        ]
        with tempfile.TemporaryDirectory() as directory:
            code, out, err = self.invoke("scan", "--output-dir", directory, "--json")
            self.assertEqual(code, 0, err)
            snapshot = json.loads(out)
            file = Path(directory) / "queue.json"
            self.assertEqual(json.loads(file.read_text()), snapshot)
            report = Path(directory) / (snapshot["generated_at"][:10] + ".md")
            self.assertIn(r"x \| \<img\> y", report.read_text())
            self.assertIn("#2", report.read_text())
            fetch.side_effect = RuntimeError("GitHub unavailable")
            code, out, err = self.invoke("scan", "--output-dir", directory)
            self.assertEqual(code, 1)
            self.assertIn("GitHub unavailable", err)
            self.assertEqual(json.loads(file.read_text()), snapshot)

    @patch.object(cli, "save")
    @patch.object(github, "open_prs", return_value=[])
    def test_preview_does_not_replace_queue(self, fetch, save):
        code, out, err = self.invoke("scan", "--limit", "7", "--include-drafts")
        self.assertEqual(code, 0, err)
        fetch.assert_called_once_with(7, True)
        save.assert_not_called()
        self.assertIn("0 scanned", out)

    @patch.object(github, "single_pr", return_value=pr(9, [check("Unit Tests")]))
    @patch.object(github, "log_hints")
    def test_diagnose_no_logs_json(self, log, fetch):
        code, out, err = self.invoke("diagnose", "9", "--no-logs", "--json")
        self.assertEqual(code, 0, err)
        self.assertEqual(json.loads(out)["number"], 9)
        fetch.assert_called_once_with(9)
        log.assert_not_called()

    @patch.object(cli.time, "sleep", side_effect=KeyboardInterrupt)
    @patch.object(cli.time, "monotonic", side_effect=[0, 30])
    @patch.object(cli, "run", side_effect=RuntimeError("rate limited"))
    def test_watch_waits_for_next_scan_on_error(self, run, clock, sleep):
        code, _, err = self.invoke("scan", "--watch")
        self.assertEqual(code, 130)
        self.assertIn("rate limited", err)
        sleep.assert_called_once_with(570)

    @patch.object(cli.time, "sleep", side_effect=KeyboardInterrupt)
    @patch.object(github, "open_prs", return_value=[])
    def test_run_watch_polls_live_queue_until_interrupt(self, fetch, sleep):
        with tempfile.TemporaryDirectory() as directory, patch.object(cli.claims, "OUTPUT", Path(directory)):
            code, out, _ = self.invoke("run", "--watch", "--limit", "2")
            self.assertEqual(code, 130)
            self.assertIn("No eligible work", out)
            fetch.assert_called_once_with()
            sleep.assert_called_once()
            [report] = Path(directory).glob("batches/*/report.json")
            self.assertEqual(json.loads(report.read_text())["processed"], 0)

    def test_run_disallows_blanket_fork_permission(self):
        for flags in (["--allow-fork-format"], ["1", "--allow-fork-format", "--watch"]):
            with self.assertRaises(SystemExit) as error:
                self.invoke("run", *flags)
            self.assertEqual(error.exception.code, 2)
