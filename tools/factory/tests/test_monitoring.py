# SPDX-License-Identifier: Apache-2.0
"""Read-only CI tracking must stay on the intended revision."""

import json
import subprocess
from pathlib import Path

from tools.factory import github, monitoring
from tools.factory.tests.test_delivery import BRANCH, COMMIT, pr
from tools.factory.tests.test_processing import BASE, HEAD, LocalTest


def check(result, **overrides):
    return dict(name="Build", status="COMPLETED", conclusion=result) | overrides


class MonitorTests(LocalTest):
    def setUp(self):
        super().setUp()
        self.packet = dict(
            number=1,
            target=dict(head_branch=BRANCH, base="release", head_repository=github.REPO),
            head_sha=HEAD,
            artifacts=str(self.root / "run"),
        )
        self.pr = self.mock(github, "single_pr")
        self.now = 0
        self.mock(monitoring.time, "monotonic", side_effect=lambda: self.now)
        self.sleep = self.mock(monitoring.time, "sleep", side_effect=self.tick)

    def tick(self, seconds):
        self.now += seconds

    def watch(self, **options):
        result = monitoring.run(self.packet, COMMIT, dry_run=False, watch=True, interval=5, timeout=20, **options)
        self.assertEqual(result, json.loads(Path(result["report"]).read_text()))
        return result

    def test_old_success_invisible_until_fresh_checks_finish(self):
        self.pr.side_effect = [
            pr(HEAD),
            dict(pr(), checks=[]),
            dict(pr(), checks=[check(None, status="IN_PROGRESS")]),
            pr(),
        ]
        report = self.watch()
        self.assertEqual(
            [r["status"] for r in report["history"]], ["awaiting_head", "no_checks", "pending", "passed"]
        )
        self.assertNotIn("counts", report["history"][0])
        self.assertEqual(report["latest"]["observed_sha"], COMMIT)
        self.assertEqual(report["status"], "passed")

    def test_no_checks_times_out_with_a_stable_report(self):
        self.pr.return_value = dict(pr(), checks=[])
        report = self.watch()
        self.assertEqual(report["status"], "timeout")
        self.assertEqual(report["latest"]["status"], "no_checks")
        self.assertEqual(self.now, 20)
        self.assertEqual(self.pr.call_count, 4)

    def test_monitor_stops_on_head_change_or_retarget(self):
        for result, status in (
            (pr(BASE), "superseded"),
            (dict(pr(), baseRefName="other"), "retargeted"),
            (dict(pr(), headRepository=None), "retargeted"),
        ):
            self.pr.return_value = result
            self.assertEqual(self.watch()["status"], status)
        self.sleep.assert_not_called()
        self.pr.side_effect = [dict(pr(), checks=[]), pr(HEAD)]
        self.assertEqual(self.watch()["status"], "superseded")

    def test_cancellation_timeout_and_skips_do_not_go_green(self):
        for conclusion, expected in (
            ("CANCELLED", "incomplete"),
            ("STALE", "incomplete"),
            ("NEUTRAL", "incomplete"),
            ("SKIPPED", "incomplete"),
            ("FAILURE", "failed"),
            ("TIMED_OUT", "failed"),
            ("ACTION_REQUIRED", "failed"),
            (None, "pending"),
        ):
            self.assertEqual(monitoring.checks(dict(checks=[check(conclusion)]))["status"], expected)

    def test_mixed_status_contexts_and_check_runs_include_actionable_failure_links(self):
        values = [
            dict(context="lint", state="PENDING"),
            dict(context="review", state="SUCCESS"),
            check(
                "FAILURE", name="Unit Tests", detailsUrl="https://example.org/job", failed_steps=["Unit Testing"]
            ),
            check("SKIPPED"),
        ]
        self.pr.return_value = dict(pr(), checks=values)
        report = self.watch()
        self.assertEqual(report["status"], "failed")
        self.assertEqual(report["latest"]["counts"], dict(passed=1, failed=1, pending=1, skipped=1, incomplete=0))
        self.assertEqual(report["latest"]["issues"][1]["category"], "tests")
        self.assertIn("https://example.org/job", monitoring.render(report))
        self.sleep.assert_not_called()

    def test_network_error_and_closed_pr_have_separate_outcomes(self):
        for exc, status in [
            (github.NotOpen("closed"), "closed"),
            (RuntimeError("rate limited"), "error"),
            (subprocess.TimeoutExpired("gh", 90), "error"),
        ]:
            self.pr.side_effect = exc
            self.assertEqual(self.watch()["status"], status)
        self.sleep.assert_not_called()

    def test_dry_run_samples_existing_head_only(self):
        self.pr.return_value = pr(HEAD)
        report = monitoring.run(self.packet, HEAD, dry_run=True)
        self.assertEqual(report["source"], "existing_head")
        self.assertEqual(report["expected_sha"], HEAD)
        self.assertIn("dry run", monitoring.render(report))
        self.assertEqual(self.pr.call_count, 1)
