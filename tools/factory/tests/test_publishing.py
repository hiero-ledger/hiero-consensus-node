# SPDX-License-Identifier: Apache-2.0
"""Offline tests of human review, approval expiry and local publication previews."""

import hashlib
import io
import json
import sys
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

from tools.factory import claims, cli, github, processing, publishing, repair
from tools.factory.tests.test_processing import BASE, HEAD, JAVA, LocalTest, order

DIFF = b"--- a/README.md\n+++ b/README.md\n@@ -1 +1 @@\n-Old\n+New\n"
DIGEST = hashlib.sha256(DIFF).hexdigest()


class Terminal(io.StringIO):
    def isatty(self):
        return True


class GateFixture(LocalTest):
    def setUp(self):
        super().setUp()
        self.tree = self.root / "tree"
        self.tree.mkdir()
        self.run = self.root / "run"
        self.run.mkdir()
        (self.run / "repair.patch").write_bytes(DIFF)
        self.target = dict(head_repository=github.REPO, head_branch="other-topic", base="release")
        self.live = order(
            **self.target,
            base_sha=BASE,
            mergeable="MERGEABLE",
            title="PR title",
            url=f"https://github.com/{github.REPO}/pull/1",
        )
        self.current = self.mock(claims, "current", return_value=(self.live, BASE, "formatting"))
        self.files = self.mock(repair, "inspect_tree", return_value=["README.md"])
        self.diff = self.mock(repair, "diff", return_value=DIFF)
        self.state = dict(
            number=1,
            head_sha=HEAD,
            base_sha=BASE,
            owner="worker",
            kind="formatting",
            expires_at="2099-01-01T00:00:00+00:00",
            status="verified",
            files=["README.md"],
            jobs=["job1"],
            worktree=str(self.tree),
            artifacts=str(self.run),
            patch=str(self.run / "repair.patch"),
            patch_sha256=DIGEST,
            review_verdict="passed",
            target=self.target,
            verifications=1,
        )
        common = dict(number=1, head_sha=HEAD, files=self.state["files"], patch_sha256=DIGEST)
        self.verified = dict(
            common, passed=True, diff_check=True, patch=self.state["patch"], tasks=["spotlessCheck"]
        )
        self.review = dict(common, verdict="passed", findings=[], source_only=False)
        self.save()
        self.prompt = Terminal()
        self.mock(sys, "stderr", new=self.prompt)
        self.mock(publishing.pwd, "getpwuid", return_value=type("Account", (), {"pw_name": "local-operator"}))
        # No HTTP, gh mutations, branch creation or shell commands should follow the live checks.
        self.commands = self.mock(claims, "git", side_effect=AssertionError("unexpected git command"))

    def save(self):
        for key, report in (("verification", self.verified), ("review", self.review)):
            path = self.run / f"{key}.json"
            claims.save_json(path, report)
            self.state[key] = str(path)
            self.state[key + "_sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()
        with claims.locked(1) as state:
            state.update(self.state)

    def decide(self, command="approve", *, reply=None):
        response = f"{command} 1 {DIGEST[:12]}\n" if reply is None else reply
        with patch.object(sys, "stdin", Terminal(response)):
            return publishing.execute(command, 1, "worker", reason="Reviewed locally")

    def preview(self):
        return publishing.execute("publish", 1, "worker", dry_run=True)


class GateTests(GateFixture):
    def test_pending_then_interactive_approval_then_repeatable_preview(self):
        pending = publishing.execute("approval", 1, "worker")
        self.assertEqual(pending["status"], "pending")
        self.assertEqual(pending["diff"], DIFF.decode())
        with self.assertRaisesRegex(RuntimeError, "pending"):
            self.preview()
        approval = self.decide()
        self.assertIn(DIFF.decode(), self.prompt.getvalue())
        self.assertIn(DIGEST, self.prompt.getvalue())
        self.assertEqual(approval["operator"], "local-operator")
        self.assertEqual(approval["scope"], "dry_run_only")
        first = self.preview()
        second = self.preview()
        self.assertNotEqual(first["report"], second["report"])
        self.assertEqual(json.loads(Path(first["report"]).read_text()), first)
        self.assertEqual(first["approval"]["report"], approval["report"])
        self.assertEqual(
            first["proposed_update"],
            dict(repository=github.REPO, ref="refs/heads/other-topic", expected_head_sha=HEAD),
        )
        self.assertTrue(first["dry_run"])
        self.assertFalse(first["published"])
        self.assertFalse(list(self.tree.iterdir()))
        self.commands.assert_not_called()

    def test_reject_reapprove_then_revoke_offline_and_keep_audit(self):
        rejected = self.decide("reject")
        with self.assertRaisesRegex(RuntimeError, "rejected"):
            self.preview()
        approved = self.decide()
        self.current.side_effect = github.NotOpen("closed")
        revoked = self.decide("revoke")
        self.current.side_effect = None
        self.assertEqual(revoked["previous"]["path"], approved["report"])
        self.assertEqual(approved["previous"]["path"], rejected["report"])
        self.assertEqual(json.loads(Path(approved["report"]).read_text())["decision"], "approved")
        with self.assertRaisesRegex(RuntimeError, "revoked"):
            self.preview()

    def test_no_implicit_stdin_or_wrong_confirmation(self):
        with (
            patch.object(sys, "stdin", io.StringIO(f"approve 1 {DIGEST[:12]}\n")),
            self.assertRaisesRegex(RuntimeError, "terminal"),
        ):
            publishing.execute("approve", 1, "worker")
        for reply in ("", "yes\n", "approve 2 " + DIGEST[:12] + "\n", "approve 1 000000000000\n"):
            with self.assertRaisesRegex(RuntimeError, "Confirmation"):
                self.decide(reply=reply)
        self.assertFalse((self.root / "publishing").exists())

    def test_destinations_and_evidence_are_checked_after_the_prompt(self):
        def changed(*args):
            self.live["head_branch"] = "another"

        with (
            patch.object(publishing, "confirm", side_effect=changed),
            self.assertRaisesRegex(claims.Unavailable, "destination"),
        ):
            self.decide()
        self.assertFalse((self.root / "publishing").exists())

    def test_second_human_decision_wins_against_in_flight_prompt(self):
        original = publishing.confirm

        def concurrent(*args):
            with patch.object(publishing, "confirm", original):
                self.decide("reject")

        with (
            patch.object(publishing, "confirm", side_effect=concurrent),
            self.assertRaisesRegex(RuntimeError, "Another human"),
        ):
            self.decide()
        with self.assertRaisesRegex(RuntimeError, "rejected"):
            self.preview()

    def test_fork_receives_only_patch_handoff(self):
        self.live.update(fork=True, head_repository="other/project")
        self.target.update(head_repository="other/project")
        self.state.update(source_only=True)
        self.review.update(source_only=True)
        self.save()
        self.decide()
        plan = self.preview()
        self.assertEqual(plan["packet"]["delivery"], "patch_only")
        self.assertIsNone(plan["proposed_update"])

    def test_invalid_owner_lease_or_replaced_claim(self):
        self.decide()
        with self.assertRaisesRegex(claims.Unavailable, "held"):
            publishing.execute("publish", 1, "other", dry_run=True)
        for fields in (dict(expires_at="2000-01-01T00:00:00+00:00"), dict(number=4), dict(status="released")):
            with claims.locked(1) as state:
                state.update(self.state | fields)
            with self.assertRaises(claims.Unavailable):
                self.preview()

    def test_new_head_changed_jobs_closed_pr_or_changed_base_stop_preview(self):
        self.decide()
        for change in (
            dict(head_sha=BASE),
            dict(base_sha=HEAD),
            dict(base="main"),
            dict(head_branch="new"),
            dict(head_repository="other/project"),
            dict(mergeable="CONFLICTING"),
            dict(failed_checks=[]),
        ):
            self.current.return_value = (self.live | change, BASE, "formatting")
            with self.subTest(change=change), self.assertRaises(claims.Unavailable):
                self.preview()
        self.current.side_effect = github.NotOpen("closed")
        with self.assertRaises(github.NotOpen):
            self.preview()

    def test_patch_review_verification_and_decision_tampering(self):
        approval = self.decide()
        for path in (self.state["patch"], self.state["verification"], self.state["review"], approval["report"]):
            file = Path(path)
            data = file.read_bytes()
            file.write_bytes(data + b"\n")
            with self.subTest(file=file), self.assertRaises(RuntimeError):
                self.preview()
            file.write_bytes(data)
        self.diff.return_value = b"new local edit"
        with self.assertRaisesRegex(RuntimeError, "no longer matches"):
            self.preview()
        self.assertEqual(list(self.root.rglob("preview-*.json")), [])

    def test_replaced_run_or_evidence_must_receive_a_new_decision(self):
        self.decide()
        self.review["reviewed_at"] = "new"
        self.save()
        with self.assertRaisesRegex(RuntimeError, "stale"):
            self.preview()
        self.decide()
        with claims.locked(1) as state:
            state["artifacts"] = str(self.root / "other")
        with self.assertRaisesRegex(RuntimeError, "stale"):
            self.preview()

    def test_invalid_receipts_fail_even_when_saved_digests_match(self):
        for obj, key, bad in (
            (self.state, "status", "repaired"),
            (self.state, "review_verdict", "changes_requested"),
            (self.verified, "passed", False),
            (self.verified, "diff_check", False),
            (self.verified, "tests", [{"status": "failed"}]),
            (self.review, "findings", [{}]),
            (self.review, "verdict", "changes_requested"),
            (self.review, "verification_sha256", "different"),
            (self.review, "head_sha", BASE),
            (self.review, "patch_sha256", "other"),
            (self.review, "files", [JAVA]),
            (self.review, "agent", {"decision": "abstain"}),
        ):
            with self.subTest(key=key), patch.dict(obj, {key: bad}):
                self.save()
                with self.assertRaises(RuntimeError):
                    self.decide()
        self.assertFalse((self.root / "publishing").exists())

    def test_java_requires_the_original_preflight_tests_and_independent_session(self):
        self.state.update(kind="compile", files=[JAVA], ai=True, repair_thread="author", preflight_thread="before")
        self.live.update(actions=[{"kind": "compile"}], failed_checks=[dict(category="compile", url="job1")])
        self.current.return_value = (self.live, BASE, "compile")
        self.files.return_value = [JAVA]
        base = dict(decision="approve", head_sha=HEAD, patch_sha256=DIGEST, findings=[])
        self.review.update(files=[JAVA], agent=dict(base, stage="final", thread_id="after"))
        preflight = self.run / "preflight-1.json"
        claims.save_json(preflight, dict(base, stage="pre-build", thread_id="before"))
        self.state["preflight"] = str(preflight)
        self.verified.update(
            files=[JAVA],
            preflight=str(preflight),
            preflight_sha256=hashlib.sha256(preflight.read_bytes()).hexdigest(),
        )
        self.save()
        with self.assertRaisesRegex(RuntimeError, "focused tests"):
            self.decide()
        self.verified.update(
            tests=[dict(task=":app:test", executed=5, skipped=1, failed=0, status="passed", exit_code=0)]
        )
        for thread in ("author", "before"):
            with patch.dict(self.review["agent"], thread_id=thread):
                self.save()
                with self.assertRaisesRegex(RuntimeError, "independent"):
                    self.decide()
        self.save()
        self.decide()
        self.assertEqual(self.preview()["packet"]["checks"]["tests"][0]["executed"], 5)
        preflight.write_bytes(preflight.read_bytes() + b"\n")
        with self.assertRaisesRegex(RuntimeError, "Pre-build evidence changed"):
            self.preview()

    def test_release_verification_and_re_review_invalidate_approval(self):
        for operation in ("release", "verify", "review"):
            self.save()
            self.decide()
            if operation == "release":
                claims.release(1, "worker")
            elif operation == "verify":
                self.diff.return_value = b"drift"
                with self.assertRaisesRegex(RuntimeError, "no longer matches"):
                    repair.execute("verify", 1, "worker")
                self.diff.return_value = DIFF
            else:
                self.diff.return_value = b"drift"
                with self.assertRaisesRegex(RuntimeError, "changed since verification"):
                    processing.review(1, "worker")
            with claims.locked(1) as state:
                self.assertNotIn("human_decision", state)

    def test_cli_has_no_publish_or_confirmation_bypass(self):
        for args in (
            ["publish", "1"],
            ["publish", "1", "--dry"],
            ["publish", "1", "--push"],
            ["approve", "1", "--yes"],
            ["run", "1", "--approve"],
        ):
            with (
                patch.object(sys, "argv", ["factory", *args]),
                redirect_stderr(io.StringIO()),
                self.assertRaises(SystemExit),
            ):
                cli.arguments()
        with self.assertRaisesRegex(RuntimeError, "dry-run"):
            publishing.execute("publish", 1, "worker")
        self.current.assert_not_called()

    def test_cli_reports_blocked_json_and_does_not_publish(self):
        args = ["factory", "publish", "1", "--owner", "worker", "--dry-run", "--json"]
        with patch.object(sys, "argv", args), redirect_stdout(io.StringIO()) as out:
            self.assertEqual(cli.main(), 1)
        result = json.loads(out.getvalue())
        self.assertEqual(result["status"], "blocked")
        self.assertFalse(result["published"])

    def test_terminal_escapes_control_sequences_without_truncating_the_diff(self):
        value = "diff\n\x1b[2J\u202e" + "x" * 50000 + "\n"
        rendered = publishing.printable_diff(value)
        self.assertNotIn("\x1b", rendered)
        self.assertNotIn("\u202e", rendered)
        self.assertTrue(rendered.endswith("x" * 50000 + "\n"))
