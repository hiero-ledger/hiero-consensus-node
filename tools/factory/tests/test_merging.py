# SPDX-License-Identifier: Apache-2.0
"""Offline merge gate tests. No GitHub mutations or Git transport leave this process."""

import io
import json
import subprocess
import sys
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

from tools.factory import (
    claims,
    cli,
    delivery,
    github,
    merging,
    monitoring,
    publishing,
    readiness,
)
from tools.factory.tests.test_delivery import BRANCH, COMMIT
from tools.factory.tests.test_factory import check, page, pr
from tools.factory.tests.test_processing import BASE, HEAD
from tools.factory.tests.test_publishing import GateFixture, Terminal

TIP = "d" * 40
MERGED = "e" * 40
REPO = dict(nameWithOwner=github.REPO, viewerPermission="WRITE", squashMergeAllowed=True)
APPROVAL = {
    "id": "review",
    "state": "APPROVED",
    "author": {"__typename": "User", "login": "reviewer"},
    "commit": {"oid": COMMIT},
}
PHRASE = f"merge 1 into release {COMMIT}\n"


def eligible(**overrides):
    return (
        pr(
            headRefOid=COMMIT,
            headRefName=BRANCH,
            headRepository={"nameWithOwner": github.REPO},
            headRef={"target": {"oid": COMMIT}},
            baseRefName="release",
            baseRefOid=BASE,
            baseRef={"target": {"oid": TIP}},
            repository=REPO,
            author={"login": "author"},
            viewer="maintainer",
            mergeStateStatus="CLEAN",
            reviewDecision="APPROVED",
            reviews=[APPROVAL],
            unresolved_threads=0,
            autoMergeRequest=None,
            isInMergeQueue=False,
            rollup_state="SUCCESS",
            checks=[check("Build", result="SUCCESS")],
        )
        | overrides
    )


def assess(**changes):
    value = eligible(**changes)
    return readiness.assess(value, monitoring.checks(value))


class ReadinessTests(unittest.TestCase):
    def test_scan_surfaces_only_ready_heads_outside_the_repair_queue(self):
        report = cli.scan_report(
            [
                eligible(),
                eligible(number=2, mergeStateStatus="BLOCKED"),
                eligible(number=3, checks=[check("Build")]),
                eligible(number=4, isDraft=True),
            ]
        )
        self.assertEqual(report["summary"]["merge_ready"], 1)
        self.assertEqual([item["number"] for item in report["merge_ready"]], [1])
        self.assertEqual([item["number"] for item in report["queue"]], [3])
        self.assertIn(COMMIT, cli.overview(report))
        self.assertIn("Ready for human merge review", cli.markdown(report))

    def test_ready_is_distinct_from_human_consent_and_access(self):
        plan = assess(repository=dict(REPO, viewerPermission="READ"))
        self.assertEqual(plan["status"], "ready")
        self.assertEqual(plan["human_approval"], "required")
        self.assertEqual(plan["base_sha"], TIP)
        self.assertEqual(plan["pr_base_sha"], BASE)

    def test_incomplete_or_blocked_github_evidence_never_goes_green(self):
        for changes in [
            dict(state="CLOSED"),
            dict(isDraft=True),
            dict(isCrossRepository=True),
            dict(author=None),
            dict(baseRefName="other\u202ebranch"),
            dict(headRepository=None),
            dict(headRef={"target": {"oid": HEAD}}),
            dict(baseRef=None),
            dict(mergeable="CONFLICTING"),
            dict(mergeable="UNKNOWN"),
            dict(isInMergeQueue=True),
            dict(autoMergeRequest={"enabledAt": "yesterday"}),
            dict(repository=dict(REPO, squashMergeAllowed=False)),
            dict(unresolved_threads=1),
            dict(reviewDecision="CHANGES_REQUESTED"),
            dict(reviewDecision=None),
            dict(reviews=[dict(APPROVAL, commit={"oid": HEAD})]),
            dict(reviews=[dict(APPROVAL, author={"__typename": "Bot", "login": "bot"})]),
            dict(reviews=[dict(APPROVAL, author={"__typename": "User", "login": "author"})]),
            dict(reviews=[APPROVAL, dict(APPROVAL, state="CHANGES_REQUESTED")]),
            dict(rollup_state=None),
            dict(rollup_state="PENDING"),
            dict(checks=[]),
            dict(checks=[check("Build", result="SKIPPED")]),
            dict(checks=[check("Build", result="SUCCESS"), dict(context="lint", state="ERROR")]),
            dict(checks=[check("Build", result="CANCELLED")]),
            *[dict(mergeStateStatus=s) for s in ("BLOCKED", "BEHIND", "DIRTY", "UNSTABLE", "UNKNOWN", None)],
        ]:
            with self.subTest(changes=changes):
                self.assertEqual(assess(**changes)["status"], "blocked")

    @patch.object(github, "graphql")
    def test_reviews_and_outdated_threads_are_paginated(self, query):
        rollup = dict(state="SUCCESS", contexts=page([check("Build", result="SUCCESS")]))
        raw = eligible(
            commits=page([dict(commit=dict(oid=COMMIT, statusCheckRollup=rollup))]),
            latestOpinionatedReviews=page([], "review-page"),
            reviewThreads=page([], "thread-page"),
        )
        query.side_effect = [
            dict(viewer={"login": "maintainer"}, repository=dict(REPO, pullRequest=raw)),
            {"node": {"latestOpinionatedReviews": page([APPROVAL])}},
            {"node": {"reviewThreads": page([dict(isResolved=False, isOutdated=True)])}},
        ]
        value = github.single_pr(1)
        plan = readiness.assess(value, monitoring.checks(value))
        self.assertEqual(value["threads"], [])
        self.assertEqual(plan["approvers"], ["reviewer"])
        self.assertEqual(plan["unresolved_threads"], 1)
        self.assertEqual(plan["status"], "blocked")

    def test_only_matching_monitor_observations_include_readiness(self):
        packet = dict(number=1, target=assess()["target"])
        with patch.object(github, "single_pr", return_value=eligible()):
            self.assertNotIn("merge_readiness", monitoring.observe(packet, HEAD))
            self.assertEqual(monitoring.observe(packet, COMMIT)["merge_readiness"], assess())


class MergeTests(GateFixture):
    def setUp(self):
        super().setUp()
        self.mock(subprocess, "run", side_effect=AssertionError("unexpected external operation"))
        self.mock(delivery, "commit_info", return_value=dict(sha=COMMIT, parent=HEAD, author="A", message="Fix"))
        self.mock(delivery, "check_remote")
        self.push = self.mock(delivery, "push")
        self.read = self.mock(github, "single_pr", return_value=eligible())
        self.response = dict(
            id="pr-1",
            number=1,
            headRefOid=COMMIT,
            baseRefName="release",
            merged=True,
            state="MERGED",
            mergeCommit={"oid": MERGED},
        )
        self.write = self.mock(
            github, "graphql", return_value={"mergePullRequest": {"pullRequest": self.response}}
        )

    def command(self, *args, stdin=None, owner="worker"):
        output = io.StringIO()
        with (
            patch.object(sys, "argv", ["factory", *args, "--json", "--owner", owner]),
            patch.object(sys, "stdin", stdin if stdin is not None else io.StringIO()),
            redirect_stdout(output),
        ):
            code = cli.main()
        return code, json.loads(output.getvalue())

    def publish_fixture(self):
        with patch.object(sys, "stdin", Terminal(f"publish 1 {BRANCH} {COMMIT}\n")):
            publishing.execute("approve", 1, "worker", commit=COMMIT)
        code, receipt = self.command("publish", "1", "--execute", "--commit", COMMIT)
        self.assertEqual(code, 0, receipt)
        self.assertTrue(receipt["published"])
        self.push.assert_called_once()
        self.assertEqual(receipt["ci"]["latest"]["merge_readiness"], assess())
        self.write.assert_not_called()
        self.read.reset_mock()
        return receipt

    def confirm(self, reply=PHRASE, **options):
        return self.command("merge", "1", "--execute", "--head", COMMIT, stdin=Terminal(reply), **options)

    def test_preview_is_non_authorizing_even_with_write_access(self):
        for args in [("readiness", "1"), ("merge", "1", "--dry-run")]:
            code, result = self.command(*args, stdin=Terminal(PHRASE))
            self.assertEqual(code, 0)
            self.assertTrue(result["dry_run"])
            self.assertFalse(result["merged"])
            self.assertEqual(result["human_approval"], "required")
            self.assertIn("No confirmed publication", result["execution_blockers"][0])
            self.assertEqual(json.loads(Path(result["report"]).read_text()), result)
        self.assertEqual(self.confirm()[0], 1)
        self.assertNotIn("LIVE", self.prompt.getvalue())
        self.push.assert_not_called()
        self.write.assert_not_called()

    def test_human_confirmation_required_after_publication(self):
        self.publish_fixture()
        code, preview = self.command("merge", "1", "--dry-run")
        self.assertEqual(code, 0)
        self.assertFalse(preview["execution_blockers"])
        code, result = self.command("merge", "1", "--execute", "--head", COMMIT, stdin=io.StringIO(PHRASE))
        self.assertEqual(code, 1)
        self.assertIn("interactive", result["error"])
        for reply in ("", "yes\n", f"publish 1 {BRANCH} {COMMIT}\n", PHRASE.replace(COMMIT, HEAD)):
            self.assertEqual(self.confirm(reply)[0], 1)
        self.write.assert_not_called()

    def test_one_pinned_squash_request_after_fresh_confirmation(self):
        self.publish_fixture()

        def transport(query, **variables):
            self.assertEqual(variables, {"pr": "pr-1", "head": COMMIT})
            self.assertIn("expectedHeadOid: $head", query)
            self.assertIn("mergeMethod: SQUASH", query)
            [path] = (self.root / "merging" / "1").glob("*.json")
            intent = json.loads(path.read_text())
            self.assertIsNone(intent["merged"])
            self.assertEqual(intent["human_approval"], "consumed")
            return {"mergePullRequest": {"pullRequest": self.response}}

        self.write.side_effect = transport
        code, result = self.confirm()
        self.assertEqual(code, 0, result)
        self.assertTrue(result["merged"])
        self.assertEqual(result["merge_commit"], MERGED)
        self.assertEqual(result["approval"]["operator"], "local-operator")
        self.assertEqual(json.loads(Path(result["report"]).read_text()), result)
        self.assertIn(TIP, self.prompt.getvalue())
        self.assertEqual(self.read.call_count, 2)
        self.assertEqual(self.confirm("")[0], 1)
        self.write.assert_called_once()

    def test_prompt_cannot_survive_a_changed_head_base_check_review_or_operator(self):
        self.publish_fixture()
        for change in (
            dict(headRefOid=HEAD),
            dict(baseRefName="another"),
            dict(baseRef={"target": {"oid": HEAD}}),
            dict(baseRefOid=HEAD),
            dict(checks=[check("Build", job=2, result="SUCCESS")]),
            dict(reviews=[dict(APPROVAL, id="replacement")]),
            dict(unresolved_threads=1),
            dict(isInMergeQueue=True),
            dict(viewer="another-maintainer"),
            dict(repository=dict(REPO, viewerPermission="READ")),
        ):
            with self.subTest(change=change):
                self.read.side_effect = [eligible(), eligible(**change)]
                code, result = self.confirm()
                self.assertEqual(code, 1)
                self.assertIn("changed", result["error"])
        self.read.side_effect = [eligible(), github.NotOpen("closed")]
        self.assertEqual(self.confirm()[0], 1)
        self.write.assert_not_called()

    def test_expiration_and_busy_claim_require_fresh_confirmation(self):
        self.publish_fixture()
        with patch.object(merging, "time") as clock:
            clock.monotonic.side_effect = [0, merging.CONFIRM_SECONDS]
            self.assertIn("expired", self.confirm()[1]["error"])
        with claims.locked(1):
            self.assertIn("busy", self.confirm()[1]["error"])
        self.write.assert_not_called()

    def test_read_only_operator_or_failed_ci_cannot_reach_prompt(self):
        self.publish_fixture()
        self.read.return_value = eligible(repository=dict(REPO, viewerPermission="READ"))
        code, result = self.confirm()
        self.assertEqual(code, 1)
        self.assertIn("write access", result["execution_blockers"][0])
        self.read.return_value = eligible(checks=[check("Build")], rollup_state="FAILURE")
        for code, result in [self.confirm(), self.command("merge", "1", "--dry-run")]:
            self.assertEqual(code, 1)
            self.assertEqual(result["status"], "blocked")
            self.assertEqual(result["ci_status"], "failed")
        self.assertNotIn("LIVE squash", self.prompt.getvalue())
        self.write.assert_not_called()

    def test_publication_is_pinned_and_tamper_evident(self):
        receipt = self.publish_fixture()
        self.assertEqual(self.confirm(owner="another")[0], 1)
        self.read.return_value = eligible(headRefName="new-source")
        self.assertEqual(self.confirm()[0], 1)
        self.read.return_value = eligible()
        Path(receipt["report"]).write_text("{}")
        self.assertIn("record has changed", self.confirm()[1]["error"])
        self.write.assert_not_called()

    def test_malformed_or_replaced_publication_cancels_the_gate(self):
        receipt = self.publish_fixture()
        path = claims.claim_directory(1) / "publication.json"

        def replace_during_confirmation():
            replacement = publishing.archive(receipt["packet"], "publication", dict(receipt))
            claims.save_json(path, replacement)
            return PHRASE

        with patch.object(Terminal, "readline", side_effect=replace_during_confirmation):
            self.assertIn("changed", self.confirm()[1]["error"])
        claims.save_json(path, {})
        self.assertIn("Malformed", self.confirm()[1]["execution_blockers"][0])
        self.write.assert_not_called()

    def test_unconfirmed_or_simulated_publication_cannot_authorize_a_merge(self):
        receipt = self.publish_fixture()
        packet = receipt["packet"]
        for other in (
            dict(receipt, published=None, status="unconfirmed"),
            dict(receipt, dry_run=True),
            dict(receipt, commit_sha=HEAD),
            dict(receipt, packet=dict(packet, recovery={"dry_run": True})),
            dict(receipt, packet=dict(packet, delivery="patch_only")),
        ):
            ref = publishing.archive(packet, "publication", other)
            claims.save_json(claims.claim_directory(1) / "publication.json", ref)
            self.assertEqual(self.confirm()[0], 1)
        self.assertNotIn("LIVE squash", self.prompt.getvalue())
        self.write.assert_not_called()

    def test_unknown_outcome_is_recorded_without_retry(self):
        self.publish_fixture()
        for reply in (
            subprocess.TimeoutExpired("gh", 90),
            {"mergePullRequest": None},
            {"mergePullRequest": {"pullRequest": dict(self.response, headRefOid=HEAD)}},
        ):
            self.write.side_effect = [reply]
            code, result = self.confirm()
            self.assertEqual(code, 1)
            self.assertEqual(result["status"], "unconfirmed")
            self.assertEqual(result["human_approval"], "consumed")
            self.assertIsNone(result["merged"])
            self.assertEqual(json.loads(Path(result["report"]).read_text()), result)
            self.write.assert_called_once()
            self.write.reset_mock()

    def test_intent_must_be_durable_before_submission(self):
        self.publish_fixture()
        with patch.object(claims, "save_json", side_effect=OSError("disk full")):
            self.assertIn("disk full", self.confirm()[1]["error"])
        self.write.assert_not_called()

    def test_explicit_mode_and_full_head_required(self):
        for args in (
            [],
            ["--execute"],
            ["--execute", "--head", ""],
            ["--dry-run", "--execute", "--head", COMMIT],
            ["--exec", "--head", COMMIT],
            ["--execute", "--head", COMMIT, "--yes"],
            ["--dry-run", "--admin"],
            ["--dry-run", "--auto"],
        ):
            with self.assertRaises(SystemExit):
                self.command("merge", "1", *args)
        for sha in [HEAD, COMMIT[:8], "main"]:
            self.assertEqual(self.command("merge", "1", "--execute", "--head", sha)[0], 1)
        self.write.assert_not_called()

    def test_worktree_pins_dry_monitor_and_preview_without_claim(self):
        (self.tree / ".git").write_text("linked")
        args = ["1", "--dry-run", "--worktree", str(self.tree)]
        for cmd in ("monitor", "merge"):
            self.commands.side_effect = [b"HEAD", COMMIT.encode(), b""]
            code, result = self.command(cmd, *args)
            self.assertEqual(code, 0, result)
            self.assertEqual(result["worktree"], str(self.tree))
            self.assertTrue(result["dry_run"])
        for values in ([b"topic"], [b"HEAD", HEAD.encode()], [b"HEAD", COMMIT.encode(), b" M source"]):
            self.commands.side_effect = values
            self.assertEqual(self.command("merge", *args)[0], 1)
        for options in (["--auto-repair", "--dry-run"], []):
            with self.assertRaises(SystemExit):
                self.command("monitor", "1", "--worktree", str(self.tree), *options)
        self.write.assert_not_called()
