# SPDX-License-Identifier: Apache-2.0
"""Exercise the publication transaction using an isolated claim and an in-memory Git transport."""

import json
import subprocess
import sys
from pathlib import Path
from unittest.mock import patch

from tools.factory import claims, cli, delivery, github, publishing
from tools.factory.tests.test_processing import BASE, HEAD
from tools.factory.tests.test_publishing import DIFF, DIGEST, GateFixture, Terminal

COMMIT = "c" * 40
BRANCH = "other-topic"


def pr(head=COMMIT):
    return dict(
        number=1,
        headRefOid=head,
        headRefName=BRANCH,
        baseRefName="release",
        headRepository={"nameWithOwner": github.REPO},
        checks=[dict(context="build", state="SUCCESS")],
    )


class TransactionTests(GateFixture):
    def setUp(self):
        super().setUp()
        self.live["head_default_branch"] = "main"
        self.parent = HEAD
        self.committed = DIFF
        self.origin = f"git@github.com:{github.REPO}.git\n"
        self.commands.side_effect = self.git_read
        self.transport = self.mock(subprocess, "run", side_effect=AssertionError("unexpected transport"))
        self.pr = self.mock(github, "single_pr", return_value=pr())

    def git_read(self, root, *args):
        self.assertEqual(root, claims.ROOT)
        if args == ("remote", "get-url", "--push", "--all", "origin"):
            return self.origin.encode()
        if args[0] == "check-ref-format":
            return b""
        self.assertEqual(args[0], "--no-replace-objects")
        if args[1] == "show":
            return f"{COMMIT}\0{self.parent}\0Operator\0Fix the issue\n".encode()
        self.assertEqual(args[1], "diff")
        self.assertEqual(args[-3:], (HEAD, COMMIT, "--"))
        return self.committed

    def approve_live(self, phrase=None):
        with patch.object(sys, "stdin", Terminal(phrase or f"publish 1 {BRANCH} {COMMIT}\n")):
            return publishing.execute("approve", 1, "worker", commit=COMMIT)

    def publish_live(self, commit=COMMIT):
        return publishing.execute("publish", 1, "worker", live=True, commit=commit)

    def test_dry_run_decisions_never_authorize_delivery(self):
        self.decide()
        with self.assertRaisesRegex(RuntimeError, "Live approval"):
            self.publish_live()
        self.assertFalse(publishing.execute("publish", 1, "worker", dry_run=True, commit=COMMIT)["published"])
        self.transport.assert_not_called()

    def test_distinct_explicit_confirmation_and_revocation(self):
        with self.assertRaisesRegex(RuntimeError, "Confirmation"):
            self.approve_live(f"approve 1 {DIGEST[:12]}\n")
        decision = self.approve_live()
        self.assertEqual(decision["scope"], "publish")
        self.assertIn("LIVE", self.prompt.getvalue())
        self.assertIn(COMMIT, self.prompt.getvalue())
        self.assertEqual(self.preview()["proposed_update"]["commit_sha"], COMMIT)
        self.decide("revoke")
        with self.assertRaisesRegex(RuntimeError, "Live approval"):
            self.publish_live()
        self.transport.assert_not_called()

    def test_reject_invalid_commit_parent_merge_and_changed_diff(self):
        for rev in ("main", "c" * 7, "--help", HEAD + "^"):
            with self.assertRaisesRegex(ValueError, "full lowercase SHA"):
                publishing.execute("approve", 1, "worker", commit=rev)
        for parent in (BASE, HEAD + " " + BASE, ""):
            self.parent = parent
            with self.assertRaisesRegex(RuntimeError, "directly"):
                self.approve_live()
        self.parent = HEAD
        self.committed = DIFF + b"more"
        with self.assertRaisesRegex(RuntimeError, "committed diff"):
            self.approve_live()
        self.transport.assert_not_called()

    def test_no_live_approval_for_forks_base_or_default_branches(self):
        packet = dict(delivery="pr_branch", target=self.target)
        for case in (
            dict(delivery="patch_only"),
            dict(target=dict(self.target, head_repository="other/repo")),
            dict(target=dict(self.target, head_branch="main")),
            dict(target=dict(self.target, head_branch="release")),
        ):
            with self.assertRaisesRegex(RuntimeError, "same-repository"):
                delivery.commit_info(packet | case, COMMIT, "main")
        self.commands.assert_not_called()
        self.transport.assert_not_called()

    def test_live_commit_and_origin_are_checked_again_before_transport(self):
        self.approve_live()
        with self.assertRaisesRegex(RuntimeError, "Live approval"):
            self.publish_live(BASE)
        self.committed = DIFF + b"drift"
        with self.assertRaisesRegex(RuntimeError, "committed diff"):
            self.publish_live()
        self.committed = DIFF
        for value in ("git@github.com:other/repo.git\n", self.origin + self.origin, ""):
            self.origin = value
            with self.assertRaisesRegex(RuntimeError, "origin push destination"):
                self.publish_live()
        self.transport.assert_not_called()

    def fake_transport(self, command, **kwargs):
        # No Git process is started. Inspect the durable one-use receipt at the simulated boundary.
        state = json.loads((claims.claim_directory(1) / "claim.json").read_text())
        self.assertNotIn("human_decision", state)
        self.assertEqual(state["status"], "publication_unconfirmed")
        self.assertEqual(
            state["publication"], json.loads((claims.claim_directory(1) / "publication.json").read_text())
        )
        ref = "refs/heads/" + BRANCH
        self.assertEqual(command[-2:], ["origin", COMMIT + ":" + ref])
        self.assertIn("--force-with-lease=" + ref + ":" + HEAD, command)
        self.assertIn("--no-follow-tags", command)
        self.assertIn("--recurse-submodules=no", command)
        self.assertNotIn("--force", command)
        self.assertEqual(kwargs["cwd"], claims.ROOT)
        return subprocess.CompletedProcess(command, 0, b"", b"")

    def test_one_use_receipt_bound_to_the_new_sha_and_resumable_after_release(self):
        self.approve_live()
        self.transport.side_effect = self.fake_transport
        result = self.publish_live()
        self.assertTrue(result["published"])
        self.assertEqual(result["commit_sha"], COMMIT)
        self.assertEqual(result, json.loads(Path(result["report"]).read_text()))
        with self.assertRaises(RuntimeError):
            self.publish_live()
        self.transport.assert_called_once()
        claims.release(1, "worker")
        _, sha, source = publishing.monitor_target(1, "worker", dry_run=False)
        self.assertEqual(sha, COMMIT)
        self.assertEqual(source, result["report"])
        with self.assertRaisesRegex(RuntimeError, "owner"):
            publishing.monitor_target(1, "other", dry_run=False)
        Path(source).write_text("{}")
        with self.assertRaisesRegex(RuntimeError, "record has changed"):
            publishing.monitor_target(1, "worker", dry_run=False)

    def test_ambiguous_transport_failure_is_never_automatically_retried(self):
        self.approve_live()
        self.transport.side_effect = subprocess.TimeoutExpired(["git"], 180)
        result = self.publish_live()
        self.assertIsNone(result["published"])
        self.assertEqual(result["status"], "unconfirmed")
        with self.assertRaises(RuntimeError):
            self.publish_live()
        self.assertEqual(publishing.monitor_target(1, "worker", dry_run=False)[1], COMMIT)
        self.transport.assert_called_once()

    def test_crash_leaves_recoverable_intent_before_first_write(self):
        self.approve_live()
        self.transport.side_effect = KeyboardInterrupt
        with self.assertRaises(KeyboardInterrupt):
            self.publish_live()
        self.assertEqual(publishing.monitor_target(1, "worker", dry_run=False)[1], COMMIT)
        with self.assertRaises(RuntimeError):
            self.publish_live()
        self.transport.assert_called_once()

    def test_post_publish_checks_use_new_head_and_preserve_publication_on_failure(self):
        self.approve_live()
        self.transport.side_effect = self.fake_transport
        self.pr.return_value["checks"] = [dict(context="ci", state="FAILURE")]
        with patch.object(
            sys, "argv", ["factory", "publish", "1", "--execute", "--commit", COMMIT, "--owner", "worker"]
        ):
            result, ok = publishing.workflow(cli.arguments())
        self.assertFalse(ok)
        self.assertTrue(result["published"])
        self.assertEqual(result["ci"]["expected_sha"], COMMIT)
        self.assertEqual(result["ci"]["status"], "failed")
        self.assertEqual(result["ci"]["source_report"], result["report"])
        self.transport.assert_called_once()

    def test_monitor_requires_a_receipt_and_explicit_modes(self):
        with self.assertRaisesRegex(RuntimeError, "No publication receipt"):
            publishing.monitor_target(1, "worker", dry_run=False)
        with self.assertRaisesRegex(RuntimeError, "exactly one"):
            publishing.execute("publish", 1, "worker", dry_run=True, live=True, commit=COMMIT)
        with self.assertRaisesRegex(RuntimeError, "requires"):
            publishing.execute("publish", 1, "worker", live=True)
        self.transport.assert_not_called()
