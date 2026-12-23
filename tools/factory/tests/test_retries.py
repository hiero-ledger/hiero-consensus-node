# SPDX-License-Identifier: Apache-2.0
"""Exercise the worker, persisted claims, repair validation and review across attempts."""

import contextlib
import io
import json
import subprocess
import sys
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

from tools.factory import (
    agents,
    claims,
    cli,
    feedback,
    processing,
    repair,
    reviewer,
    selection,
    testing,
)
from tools.factory.tests.test_agents import DOC, REVIEW, edit, proposal, verdict
from tools.factory.tests.test_processing import BASE, HEAD, JAVA, LocalTest, order


def propose(text, *others, path=DOC):
    return dict(proposal(), edits=[edit(text=text, name=path), *others])


def reject(path=DOC, reason="Fix spelling"):
    return dict(verdict("changes_requested"), findings=[dict(path=path, reason=reason)])


class RetryTests(LocalTest):
    """The only substitutes are Git/GitHub, Gradle and the external agents."""

    def setUp(self):
        super().setUp()
        self.tree = self.root / "checkout"
        self.tree.mkdir()
        self.run_dir = self.root / "run"
        self.run_dir.mkdir()
        self.args = Namespace(
            numbers=[1],
            limit=1,
            dry_run=False,
            owner="worker",
            lease_minutes=30,
            allow_fork_format=False,
            ai=True,
            max_retries=None,
        )
        self.before = {DOC: b"# Heading\nOld\n"}
        self.live = self.mock(claims, "check_live")
        self.mock(claims, "git", side_effect=self.git)
        self.mock(repair, "git", side_effect=self.git)
        self.mock(repair, "inspect_tree", side_effect=self.changed)
        self.mock(repair, "diff", side_effect=self.diff)
        self.rules = self.mock(processing.subprocess, "run", side_effect=self.review)
        self.ask = self.mock(agents, "ask")
        self.build = self.mock(repair, "gradle", return_value=0)

    def git(self, tree, *args):
        if args[0] == "show":
            return self.before[args[1].split(":", 1)[1]]
        self.assertEqual(args[:2], ("diff", "--check"))
        if b" \n" in self.diff(tree):
            raise claims.DiffCheckFailure(b"README.md:2: trailing whitespace.\n+not forwarded\n")
        return b""

    def changed(self, state):
        return sorted(name for name, data in self.before.items() if (self.tree / name).read_bytes() != data)

    def diff(self, tree):
        return b"".join(name.encode() + b"\n" + (tree / name).read_bytes() for name in self.changed(None))

    def review(self, args, *, input, cwd, **kwargs):
        request = json.loads(input)
        self.assertEqual(Path(request["artifacts"]), cwd)
        evidence = json.loads((cwd / "verification.json").read_text())
        self.assertTrue(evidence["passed"])
        self.assertEqual(request["patch_sha256"], evidence["patch_sha256"])
        report = dict(
            number=1,
            head_sha=HEAD,
            files=self.changed(None),
            patch_sha256=request["patch_sha256"],
            findings=[],
            verdict="passed",
            verification_tasks=evidence["tasks"],
            tests_executed=0,
            source_only=False,
        )
        return subprocess.CompletedProcess(args, 0, json.dumps(report))

    def batch(self, *responses):
        for name, data in self.before.items():
            src = self.tree / name
            src.parent.mkdir(parents=True, exist_ok=True)
            src.write_bytes(data)
        threads = [dict(REVIEW, path=name) for name in self.before]
        with claims.locked(1) as state:
            state.update(
                number=1,
                worktree=str(self.tree),
                artifacts=str(self.run_dir),
                scope=list(self.before),
                status="claimed",
                kind="review",
                attempts=0,
                ai=True,
                owner="worker",
                head_sha=HEAD,
                base_sha=BASE,
                threads=threads,
                expires_at="2099-01-01T00:00:00+00:00",
                jobs=["discussion"],
            )
        self.mock(claims, "acquire", return_value=state)
        self.mock(processing, "candidates", return_value=[order(kind="review", review_threads=threads)])

        def answer(role, payload):
            step = self.ask.call_count
            response = responses[step - 1]
            if callable(response):
                response = response(payload)
            self.assertEqual(role, "repair" if "edits" in response else "review")
            return dict(response, thread_id=response.get("id", str(step)))

        self.ask.side_effect = answer
        report = processing.run(self.args)
        self.assertEqual(json.loads(Path(report["report"]).read_text()), report)
        self.assertEqual(report["processed"], 1)
        item = report["results"][0]
        self.assertEqual(
            report["status"], "complete" if item["status"] == "ready_for_review" else "needs_attention"
        )
        self.assertEqual(item["status"], item["attempts"][-1]["status"])
        return item

    def test_verification_then_review_retries_start_from_original_with_private_history(self):
        self.args.max_retries = 2
        item = self.batch(propose("Wrong "), propose("Wrong"), reject(), propose("Right"), verdict())
        one, two, three = item["attempts"]
        self.assertEqual(
            [one["status"], two["status"], three["status"]],
            ["verification_failed", "changes_requested", "ready_for_review"],
        )
        self.assertEqual(one["feedback"]["source"], "diff_check")
        self.assertEqual(two["feedback"]["source"], "review")
        self.assertEqual(len({a["patch_sha256"] for a in item["attempts"]}), 3)
        self.assertEqual(self.rules.call_count, 2)
        self.assertEqual(item["review"], three["review"])
        self.assertNotIn("reason", item)
        self.assertEqual(item["findings"], [])
        first, retry, review, again, final = [c.args[1] for c in self.ask.call_args_list]
        self.assertEqual(first["source"], retry["source"])
        self.assertEqual(first["source"], again["source"])
        self.assertEqual(again["retry"]["patch"], Path(two["patch"]).read_text())
        self.assertEqual(retry["retry"]["patch"], Path(one["patch"]).read_text())
        self.assertNotIn("not forwarded", str(retry))
        history = json.loads((Path(three["artifacts"]) / "feedback.json").read_text())
        self.assertEqual(history, again["retry"]["history"])
        self.assertEqual([v["feedback"] for v in history], [one["feedback"], two["feedback"]])
        for reviewer_input in (review, final):
            self.assertNotIn("retry", reviewer_input)
            self.assertNotIn("Fix spelling", str(reviewer_input))
        self.assertEqual((self.tree / DOC).read_text(), "# Heading\nRight\n")

    def test_default_budget_with_a_second_rejection_keeps_last_patch(self):
        item = self.batch(propose("Wrong"), reject(), propose("Another"), reject())
        self.assertEqual(item["status"], "changes_requested")
        self.assertEqual(item["stop_reason"], "Retry budget exhausted")
        self.assertEqual(self.ask.call_count, 4)
        self.assertEqual(Path(item["patch"]).read_bytes(), self.diff(self.tree))

    def test_zero_retries_preserves_rejected_patch(self):
        self.args.max_retries = 0
        item = self.batch(propose("Wrong "))
        self.assertEqual(item["status"], "verification_failed")
        self.assertEqual(item["stop_reason"], "Retry budget exhausted")
        self.assertEqual(self.ask.call_count, 1)
        self.rules.assert_not_called()

    def test_no_retry_for_review_abstention(self):
        item = self.batch(propose("Wrong"), dict(reject(), decision="abstain"))
        self.assertEqual(item["status"], "changes_requested")
        self.assertEqual(item["agent_decision"], "abstain")
        self.assertEqual(self.ask.call_count, 2)

    def test_detects_cycle_before_reinstalling_prior_patch(self):
        self.args.max_retries = 2
        item = self.batch(propose("One "), propose("Two "), propose("One "))
        self.assertEqual(item["status"], "no_progress")
        self.assertEqual((self.tree / DOC).read_bytes(), b"# Heading\nTwo \n")
        self.assertFalse((self.run_dir / "attempt-3/repair.patch").exists())
        self.assertEqual(self.ask.call_count, 3)

    def test_drop_previous_file_without_discarding_unrelated_work(self):
        self.before["Guide.md"] = b"Header\nOriginal\n"
        item = self.batch(propose("Old ", edit(text="First", name="Guide.md")), propose("Right"), verdict())
        self.assertEqual(item["status"], "ready_for_review")
        self.assertEqual((self.tree / "Guide.md").read_bytes(), self.before["Guide.md"])
        self.assertEqual(self.changed(None), [DOC])

    def test_no_write_on_concurrent_user_change(self):
        def edit_during_call(_):
            (self.tree / DOC).write_text("Manual changes\n")
            return propose("Right")

        item = self.batch(propose("Wrong "), edit_during_call)
        self.assertEqual(item["status"], "error")
        self.assertIn("no longer matches", item["error"])
        self.assertEqual((self.tree / DOC).read_text(), "Manual changes\n")

    def test_replacement_cannot_expand_scope(self):
        item = self.batch(propose("Wrong "), propose("Right", path="Other.md"))
        self.assertEqual(item["status"], "error")
        self.assertIn("outside allowed", item["error"])
        self.assertEqual((self.tree / DOC).read_bytes(), b"# Heading\nWrong \n")

    def test_previous_reviewer_cannot_be_repairer(self):
        item = self.batch(propose("Wrong"), reject(), dict(propose("Right"), id="2"))
        self.assertIn("fresh session", item["error"])
        self.assertEqual((self.tree / DOC).read_bytes(), b"# Heading\nWrong\n")

    def test_changed_head_between_attempts_stops_before_another_agent(self):
        def moved_after_rejection(state):
            if state.get("verification"):
                raise claims.Unavailable("moved")

        self.live.side_effect = moved_after_rejection
        item = self.batch(propose("Wrong "))
        self.assertEqual(item["status"], "stopped")
        self.assertEqual(item["stage"], "retry")
        self.assertEqual(self.ask.call_count, 1)
        self.assertEqual((self.tree / DOC).read_bytes(), b"# Heading\nWrong \n")

    def test_modified_rejection_during_retry_cannot_authorize_replacement(self):
        def tamper(_):
            (self.run_dir / "attempt-1/review.json").write_text("{}")
            return propose("Right")

        item = self.batch(propose("Wrong"), reject(), tamper)
        self.assertEqual(item["status"], "error")
        self.assertIn("review evidence changed", item["error"])
        self.assertEqual((self.tree / DOC).read_bytes(), b"# Heading\nWrong\n")

    def test_retry_declines_without_removing_rejected_patch(self):
        item = self.batch(propose("Wrong "), dict(proposal(), decision="abstain", edits=[]))
        self.assertEqual(item["status"], "abstained")
        self.assertEqual((self.tree / DOC).read_bytes(), b"# Heading\nWrong \n")

    def java(self):
        self.before = {JAVA: b"package demo;\n// Old\n"}
        self.mock(repair, "format_sources", return_value=(0, {}))
        self.mock(reviewer, "review_tasks", return_value=[":example:spotlessJavaCheck"])
        self.mock(selection, "automatic", return_value={"groups": [{}], "unresolved": []})
        self.failed = dict(
            status="failed",
            task=":example:test",
            log="tests.log",
            failed=1,
            executed=1,
            missing=[],
            diagnostics=[{"class": "WorkerTest", "method": "calculates", "symptom": "assertion"}],
            exit_code=1,
        )
        self.passed = dict(self.failed, status="passed", failed=0, exit_code=0, diagnostics=[])
        self.test_group = self.mock(testing, "run_group", return_value=self.passed)

    def test_java_preflight_blocks_build_and_is_renewed_before_retry(self):
        self.java()
        item = self.batch(
            propose("// Wrong", path=JAVA), reject(JAVA), propose("// Right", path=JAVA), verdict(), verdict()
        )
        self.assertEqual(item["status"], "ready_for_review")
        self.assertEqual(item["attempts"][0]["feedback"]["source"], "preflight")
        self.assertEqual(self.build.call_count, 1)
        self.assertEqual(self.test_group.call_count, 1)
        stages = [c.args[1].get("stage") for c in self.ask.call_args_list]
        self.assertEqual(stages, [None, "pre-build", None, "pre-build", "final"])
        for attempt in item["attempts"]:
            preflight = json.loads((Path(attempt["artifacts"]) / "preflight-1.json").read_text())
            self.assertEqual(attempt["patch_sha256"], preflight["patch_sha256"])

    def test_focused_failure_informs_new_repair_and_repeats_all_checks(self):
        self.java()
        self.test_group.side_effect = [self.failed, self.passed]
        item = self.batch(
            propose("// Wrong", path=JAVA), verdict(), propose("// Right", path=JAVA), verdict(), verdict()
        )
        self.assertEqual(item["status"], "ready_for_review")
        self.assertEqual(self.build.call_count, 2)
        self.assertEqual(self.test_group.call_count, 2)
        self.rules.assert_called_once()
        details = self.ask.call_args_list[2].args[1]["retry"]["history"][0]["feedback"]
        self.assertEqual(details["source"], "focused_tests")
        self.assertEqual(details["findings"][0]["method"], "calculates")
        self.assertNotIn("tests.log", str(details))

    def test_infrastructure_failure_does_not_prompt_a_rewrite(self):
        self.java()

        def fail(tree, tasks, log):
            log.write_text("Could not resolve dependency\n")
            return 1

        self.build.side_effect = fail
        item = self.batch(propose("// Wrong", path=JAVA), verdict())
        self.assertEqual(item["status"], "error")
        self.assertEqual(self.ask.call_count, 2)
        self.test_group.assert_not_called()
        self.rules.assert_not_called()

    def test_compile_failure_only_shares_in_scope_diagnostic(self):
        self.java()

        def build(tree, tasks, log):
            if self.build.call_count == 1:
                log.write_text(
                    f"{tree}/{JAVA}:2: error: cannot find symbol\n  symbol: class Broken\n"
                    "user details\nOther.java:42: error: unrelated\n"
                )
                return 1
            return 0

        self.build.side_effect = build
        item = self.batch(
            propose("// Wrong", path=JAVA), verdict(), propose("// Right", path=JAVA), verdict(), verdict()
        )
        self.assertEqual(item["status"], "ready_for_review")
        details = self.ask.call_args_list[2].args[1]["retry"]["history"][0]["feedback"]
        self.assertEqual(details["source"], "compile")
        self.assertEqual(
            details["findings"],
            [dict(path=JAVA, line=2, error="cannot find symbol", details=["symbol: class Broken"])],
        )
        self.assertEqual(self.build.call_count, 2)
        self.test_group.assert_called_once()


class FeedbackTests(LocalTest):
    def test_test_run_counter_is_separate_from_repair_budget(self):
        with claims.locked(1) as state:
            state.update(
                number=1,
                owner="worker",
                kind="tests",
                head_sha=HEAD,
                ai=True,
                attempts=0,
                worktree=str(self.root),
                artifacts=str(self.root),
                status="claimed",
                expires_at="2099-01-01T00:00:00+00:00",
            )
        self.mock(testing, "clean_claim", return_value=[])
        self.mock(selection, "automatic", side_effect=lambda *_: {"groups": [{}], "unresolved": []})
        self.mock(testing, "run_group", return_value={"status": "failed"})
        for i in (1, 2):
            result = testing.execute(1, "worker")
            self.assertEqual(Path(result["report"]).name, f"tests-{i}.json")
        with self.assertRaisesRegex(RuntimeError, "Test attempt limit reached"):
            testing.execute(1, "worker")
        with claims.locked(1) as state:
            self.assertEqual(state["attempts"], 0)
            self.assertEqual(state["test_attempts"], 2)

    def test_excludes_incomplete_or_environment_evidence(self):
        result = dict(
            exit_code=1,
            status="failed",
            task=":example:test",
            failed=1,
            missing=[],
            diagnostics=[{"class": "Suite", "symptom": "assertion"}],
        )
        for change in (
            dict(exit_code=124),
            dict(missing=["Other"]),
            dict(invalid_report=True),
            dict(diagnostics=[]),
            dict(diagnostics=[{"symptom": "container unavailable"}]),
            dict(diagnostics=[{"symptom": "node readiness timeout"}]),
        ):
            self.assertIsNone(feedback.focused(self.root, [JAVA], result | change))

    def test_formatting_feedback_requires_unique_scoped_path_and_task(self):
        log = self.root / "log"
        relative = JAVA.split("example/")[1]
        log.write_text(
            "Execution failed for task ':example:spotlessJavaCheck'.\n"
            f"> The following files had format violations:\n     {relative}\n          @@ -1,5 +1,4 @@\n"
        )
        self.assertEqual(feedback.build(self.root, [JAVA], log)["source"], "spotless")
        self.assertIsNone(feedback.build(self.root, [JAVA, JAVA.replace("example", "other")], log))
        self.assertIsNone(feedback.build(self.root, [DOC], log))

    def test_no_sensitive_or_unscoped_feedback(self):
        for response in (reject("Other.md"), reject(reason="password=secret"), verdict("changes_requested")):
            self.assertIsNone(feedback.agent(dict(response, stage="final"), {DOC: [2]}))
        log = self.root / "log"
        log.write_text(f"{JAVA}:1: error: api_key=not-for-an-agent\n")
        self.assertIsNone(feedback.build(self.root, [JAVA], log))

    def test_cli_rejects_unbounded_or_non_ai_retries(self):
        for flags in (["--ai", "--max-retries", "-1"], ["--ai", "--max-retries", "3"], ["--max-retries", "1"]):
            with (
                patch.object(sys, "argv", ["factory", "run", *flags]),
                contextlib.redirect_stderr(io.StringIO()),
                self.assertRaises(SystemExit),
            ):
                cli.arguments()
