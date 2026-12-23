# SPDX-License-Identifier: Apache-2.0
"""Recorded publication through CI and independent review, with no real Git or network writes."""

import io
import json
import subprocess
import sys
from contextlib import redirect_stderr
from pathlib import Path
from unittest.mock import patch

from tools.factory import (
    claims,
    cli,
    delivery,
    github,
    monitoring,
    publishing,
    recovery,
    repair,
    triage,
)
from tools.factory.tests.test_delivery import BRANCH, COMMIT
from tools.factory.tests.test_factory import check, pr
from tools.factory.tests.test_processing import BASE
from tools.factory.tests.test_publishing import DIGEST, GateFixture, Terminal

NEXT = "d" * 40
FAILURE = check("Compile and Spotless Check", job=99, steps=["Spotless Check"])


class RecoveryTests(GateFixture):
    def setUp(self):
        super().setUp()
        self.mock(claims, "TREES", new=self.root / "trees")
        self.prepare = self.mock(claims, "prepare", side_effect=self.checkout)
        self.remote = self.mock(delivery, "push", side_effect=self.transport)
        self.mock(delivery, "check_remote")
        self.mock(
            delivery,
            "commit_info",
            side_effect=lambda pkt, sha, default: dict(
                sha=sha, parent=pkt["head_sha"], author="Example", message="A change"
            ),
        )
        self.github = self.mock(github, "single_pr", return_value=self.current_pr())
        self.mock(repair, "git", return_value=b"")
        self.gradle = self.mock(repair, "gradle", side_effect=[1, 0])
        self.mock(repair, "formatted_files", return_value={"README.md": b"New\n"})
        self.files.side_effect = (
            lambda state: [] if (Path(state["worktree"]) / "README.md").read_bytes() == b"Old\n" else ["README.md"]
        )
        (self.tree / "README.md").write_bytes(b"New\n")
        self.rules = self.mock(subprocess, "run", side_effect=self.review_rules)

    def current_pr(self, head=COMMIT, checks=None, **changes):
        return (
            pr(
                checks=[FAILURE] if checks is None else checks,
                headRefOid=head,
                baseRefOid=BASE,
                headRefName=BRANCH,
                headRepository={"nameWithOwner": github.REPO},
                baseRefName="release",
            )
            | changes
        )

    def transport(self, packet, sha):
        self.assertEqual(packet["commit"]["sha"], sha)
        after = self.current_pr(sha, checks=[FAILURE] if sha == COMMIT else [check("Build", result="SUCCESS")])
        self.github.return_value = after
        self.current.return_value = (triage.work_order(after), BASE, "formatting")

    def checkout(self, number, head, base, path, **kwargs):
        self.assertEqual(head, COMMIT)
        path.mkdir(parents=True)
        (path / "README.md").write_bytes(b"Old\n")
        return ["README.md"]

    def review_rules(self, cmd, *, input, **kwargs):
        self.assertTrue(cmd[-1].endswith("reviewer.py"))
        request = json.loads(input)
        report = dict(
            number=1,
            head_sha=request["head_sha"],
            files=["README.md"],
            patch_sha256=DIGEST,
            verdict="passed",
            findings=[],
            source_only=False,
            verification_tasks=["spotlessCheck"],
        )
        return subprocess.CompletedProcess(cmd, 0, json.dumps(report))

    def workflow(self, command, *opts):
        with patch.object(sys, "argv", ["factory", command, "1", "--owner", "worker", *opts]):
            return publishing.workflow(cli.arguments())

    def approve_commit(self, sha=COMMIT):
        with patch.object(sys, "stdin", Terminal(f"publish 1 {BRANCH} {sha}\n")):
            return self.workflow("approve", "--publish-commit", sha)[0]

    def first_publication(self):
        self.approve_commit()
        result, ok = self.workflow("publish", "--execute", "--commit", COMMIT)
        self.assertTrue(result["published"])
        self.assertFalse(ok)
        return result

    def test_confirmed_failure_creates_new_claim_and_requires_second_explicit_approval(self):
        first = self.approve_commit()
        result, ok = self.workflow("publish", "--execute", "--commit", COMMIT, "--auto-repair")
        self.assertFalse(ok)  # the published head still has a failing check
        self.assertEqual(result["ci"]["status"], "failed")
        follow = result["recovery"]
        self.assertEqual(follow["status"], "ready_for_review")
        self.assertFalse(follow["republished"])
        self.assertEqual(follow["human_approval"], "pending")
        self.assertNotEqual(follow["worktree"], str(self.tree))
        self.assertEqual(follow["trigger"]["ci"]["path"], result["ci"]["report"])
        self.assertEqual(follow["trigger"]["publication"]["path"], result["report"])
        self.assertEqual(follow["trigger"]["failures"][0]["job_id"], 99)
        self.assertEqual(self.gradle.call_count, 2)
        self.rules.assert_called_once()
        self.remote.assert_called_once()
        with claims.locked(1) as state:
            self.assertNotIn("human_decision", state)
            self.assertNotIn("publication", state)
            self.assertEqual(state["head_sha"], COMMIT)
        with self.assertRaisesRegex(RuntimeError, "Live approval"):
            self.workflow("publish", "--execute", "--commit", NEXT)
        with self.assertRaisesRegex(RuntimeError, "pending"):
            self.preview()
        # A replayed decision must be stale even when the resulting patch digest is identical.
        with claims.locked(1) as state:
            state["human_decision"] = result["approval"]
        with self.assertRaisesRegex(RuntimeError, "unused live approval"):
            self.workflow("publish", "--execute", "--commit", COMMIT)
        self.remote.assert_called_once()
        self.decide()
        with self.assertRaisesRegex(RuntimeError, "Live approval"):
            self.workflow("publish", "--execute", "--commit", NEXT)
        second = self.approve_commit(NEXT)
        self.assertNotEqual(first["packet"], second["packet"])
        self.assertEqual(second["packet"]["commit"]["parent"], COMMIT)
        republished, ok = self.workflow("publish", "--execute", "--commit", NEXT, "--auto-repair")
        self.assertTrue(ok)
        self.assertEqual(republished["ci"]["expected_sha"], NEXT)
        self.assertEqual(republished["recovery"]["status"], "not_triggered")
        self.assertEqual(self.remote.call_count, 2)
        self.prepare.assert_called_once()

    def test_monitor_recovery_is_idempotent_and_does_not_republish(self):
        self.first_publication()
        repair_result, _ = self.workflow("monitor", "--auto-repair")
        self.assertEqual(repair_result["recovery"]["status"], "ready_for_review")
        self.decide()
        again, ok = self.workflow("monitor", "--auto-repair")
        self.assertFalse(ok)
        self.assertIn("Already attempted", again["recovery"]["reason"])
        self.assertEqual(self.preview()["status"], "preview")
        self.prepare.assert_called_once()
        self.remote.assert_called_once()

    def test_live_publication_waits_for_the_new_failures_without_an_extra_watch_flag(self):
        self.approve_commit()
        previous = self.current_pr(head=self.state["head_sha"], checks=[check("Build", result="SUCCESS")])
        self.github.side_effect = [
            previous,
            self.current_pr(checks=[]),
            self.current_pr(checks=[FAILURE, dict(check("Other"), status="IN_PROGRESS")]),
            self.current_pr(),
            self.current_pr(),  # refresh before acquiring a new claim
        ]
        with patch.object(monitoring.time, "sleep") as sleep:
            result, ok = self.workflow("publish", "--execute", "--commit", COMMIT, "--auto-repair")
        self.assertFalse(ok)
        self.assertEqual(sleep.call_count, 3)
        self.assertEqual(
            [e["status"] for e in result["ci"]["history"]],
            ["awaiting_head", "no_checks", "failed", "failed"],
        )
        self.assertEqual(result["recovery"]["status"], "ready_for_review")
        self.remote.assert_called_once()

    def test_stale_job_between_poll_and_checkout_is_not_repaired(self):
        self.first_publication()
        self.current.return_value[0]["failed_checks"][0]["job_id"] = 100
        result, _ = self.workflow("monitor", "--auto-repair")
        self.assertIn("failing jobs changed", result["recovery"]["reason"])
        self.prepare.assert_not_called()

    def test_replaced_claim_never_overwritten(self):
        self.first_publication()
        claims.release(1, "worker")
        result, _ = self.workflow("monitor", "--auto-repair")
        self.assertIn("released or replaced", result["recovery"]["reason"])
        self.prepare.assert_not_called()

    def test_unconfirmed_push_is_not_repaired_even_if_head_is_visible(self):
        self.approve_commit()
        self.remote.side_effect = RuntimeError("unknown outcome")
        self.workflow("publish", "--execute", "--commit", COMMIT)
        result, _ = self.workflow("monitor", "--auto-repair")
        self.assertEqual(result["recovery"]["status"], "blocked")
        self.assertIn("confirmed publication", result["recovery"]["reason"])
        self.prepare.assert_not_called()

    def test_ci_or_publication_evidence_drift_prevents_approval(self):
        self.first_publication()
        result, _ = self.workflow("monitor", "--auto-repair")
        context = result["recovery"]["trigger"]
        for key in ("ci", "publication"):
            path = Path(context[key]["path"])
            saved = path.read_bytes()
            path.write_bytes(saved + b"\n")
            with self.assertRaisesRegex(RuntimeError, "record has changed"):
                self.approve_commit(NEXT)
            path.write_bytes(saved)
        self.current.return_value[0]["head_branch"] = "renamed"
        with self.assertRaisesRegex(RuntimeError, "destination"):
            self.decide()
        self.remote.assert_called_once()

    def test_ineligible_outcomes_never_start_the_worker(self):
        self.first_publication()
        for checks in (
            [],
            [check("Compile", steps=["Spotless Check"], result="TIMED_OUT")],
            [check("Codeowners Check")],
            [check("Build", result="SUCCESS")],
            [FAILURE, check("Units", steps=["Compile Application Code"])],
            [FAILURE, check("Other", result="CANCELLED")],
            [FAILURE, dict(check("Other"), status="QUEUED")],
        ):
            self.github.return_value = self.current_pr(checks=checks)
            result, _ = self.workflow("monitor", "--auto-repair")
            self.assertIn(result["recovery"]["status"], ["blocked", "not_triggered"])
        self.github.return_value = self.current_pr(head=NEXT)
        result, _ = self.workflow("monitor", "--auto-repair")
        self.assertEqual(result["status"], "superseded")
        self.assertEqual(result["recovery"]["status"], "not_triggered")
        self.prepare.assert_not_called()
        self.gradle.assert_not_called()

    def test_simulated_repair_does_not_overwrite_a_live_decision_or_allow_live_approval(self):
        self.approve_commit()
        before = (claims.claim_directory(1) / "claim.json").read_bytes()
        self.current.return_value = (triage.work_order(self.github.return_value), BASE, "formatting")
        result, ok = self.workflow("monitor", "--dry-run", "--auto-repair")
        self.assertTrue(ok)
        self.assertEqual(result["recovery"]["status"], "ready_for_review")
        self.assertTrue(result["recovery"]["dry_run"])
        self.assertEqual(self.workflow("approval", "--simulation")[0]["status"], "pending")
        with self.assertRaisesRegex(RuntimeError, "pending"):
            self.workflow("publish", "--dry-run", "--simulation")
        with self.assertRaisesRegex(RuntimeError, "Simulation claims"):
            publishing.execute("approve", 1, "worker", simulation=True, commit=NEXT)
        with patch.object(sys, "stdin", Terminal(f"approve 1 {DIGEST[:12]}\n")):
            self.workflow("approve", "--simulation")
        result, ok = self.workflow("publish", "--dry-run", "--simulation")
        self.assertTrue(ok)
        self.assertFalse(result["published"])
        self.assertEqual(result["packet"]["recovery"]["kind"], "formatting")
        self.assertEqual(result["packet"]["head_sha"], COMMIT)
        claims.release(1, "worker", simulation=True)
        self.assertEqual((claims.claim_directory(1) / "claim.json").read_bytes(), before)
        self.remote.assert_not_called()

    def test_failed_verification_stops_before_a_new_approval(self):
        self.gradle.side_effect = [1, 1]
        self.first_publication()
        result, ok = self.workflow("monitor", "--auto-repair")
        self.assertFalse(ok)
        self.assertEqual(result["recovery"]["status"], "error")
        self.assertEqual(result["recovery"]["stage"], "verify")
        self.rules.assert_not_called()
        with self.assertRaisesRegex(RuntimeError, "verify"):
            self.decide()
        self.remote.assert_called_once()

    def test_wrong_ci_source_or_forged_report_rejected(self):
        result = self.first_publication()
        ci = result["ci"]
        packet = result["packet"]
        for change in (
            dict(source="existing_head"),
            dict(expected_sha=NEXT),
            dict(number=3),
            dict(source_report="other"),
        ):
            with self.assertRaises(claims.Unavailable):
                recovery.trigger(packet, ci | change, "worker")
        Path(ci["report"]).write_text("{}")
        with self.assertRaisesRegex(claims.Unavailable, "report changed"):
            recovery.trigger(packet, ci, "worker")

    def test_settle_watch_does_not_dispatch_while_other_jobs_are_running(self):
        self.first_publication()
        pending = self.current_pr(checks=[FAILURE, dict(check("Other"), status="IN_PROGRESS")])
        self.github.side_effect = [pending, self.current_pr(checks=[check("Build", result="SUCCESS")])]
        with patch.object(monitoring.time, "sleep") as sleep:
            result, ok = self.workflow("monitor", "--watch", "--auto-repair")
        self.assertTrue(ok)
        self.assertEqual([p["status"] for p in result["history"]], ["failed", "passed"])
        sleep.assert_called_once()
        self.prepare.assert_not_called()

    def test_reject_invalid_combinations_before_any_action(self):
        for flags in (
            ["monitor", "1", "--ai"],
            ["monitor", "1", "--max-retries", "1", "--auto-repair"],
            ["monitor", "1", "--auto-repair", "--allow-fork-format"],
            ["approve", "1", "--simulation", "--publish-commit", COMMIT],
            ["publish", "1", "--execute", "--commit", COMMIT, "--simulation"],
            ["publish", "1", "--simulation", "--auto-repair", "--dry-run"],
        ):
            with (
                patch.object(sys, "argv", ["factory", *flags]),
                redirect_stderr(io.StringIO()),
                self.assertRaises(SystemExit),
            ):
                cli.arguments()
        self.remote.assert_not_called()
