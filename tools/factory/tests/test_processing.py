# SPDX-License-Identifier: Apache-2.0
"""Offline regression tests for the batch worker, isolated formatter and patch review."""

import hashlib
import json
import tempfile
import unittest
from argparse import Namespace
from pathlib import Path
from unittest.mock import patch

from tools.factory import claims, github, processing, repair, reviewer, testing

HEAD = "a" * 40
BASE = "b" * 40
JAVA = "platform-sdk/example/src/test/java/demo/WorkerTest.java"


def order(n=1, kind="formatting", **overrides):
    return (
        dict(
            number=n,
            head_sha=HEAD,
            draft=False,
            fork=False,
            blockers=[],
            actions=[{"kind": kind}],
            failed_checks=[{"category": kind, "url": "job1"}],
        )
        | overrides
    )


class LocalTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.mock(claims, "OUTPUT", new=self.root)
        self.mock(claims, "common_dir", return_value=self.root)

    def mock(self, module, name, **options):
        obj = patch.object(module, name, **options)
        self.addCleanup(obj.stop)
        return obj.start()


class BatchTests(LocalTest):
    def setUp(self):
        super().setUp()
        self.args = Namespace(
            numbers=[],
            limit=None,
            dry_run=False,
            owner="worker",
            lease_minutes=30,
            allow_fork_format=False,
            ai=False,
        )
        self.state = dict(artifacts="run", worktree="tree", jobs=["job1"])
        self.acquire = self.mock(claims, "acquire", return_value=self.state)
        self.repair = self.mock(
            repair, "execute", return_value=dict(patch="fix", patch_sha256="hash", verification="evidence")
        )
        self.review = self.mock(
            processing, "review", return_value=dict(report="review", verdict="passed", findings=[])
        )
        self.test = self.mock(
            testing, "execute", return_value=dict(report="tests", status="passed", results=[{"executed": 4}])
        )

    def batch(self, *orders):
        with patch.object(processing, "candidates", return_value=orders):
            report = processing.run(self.args)
        if not self.args.dry_run:
            self.assertEqual(json.loads(Path(report["report"]).read_text()), report)
        return report

    def test_skip_ineligible_busy_and_stale_before_one_repair(self):
        self.acquire.side_effect = [claims.Unavailable("busy"), github.NotOpen("closed"), self.state]
        report = self.batch(
            order(1, fork=True),
            order(2, draft=True),
            order(3, "review"),
            order(4, actions=[{"kind": "tests"}, {"kind": "conflict"}]),
            order(5),
            order(6),
            order(7),
            order(8),
        )
        self.assertEqual([r["status"] for r in report["results"]], ["skipped"] * 6 + ["ready_for_review"])
        self.assertEqual(report["processed"], 1)
        self.acquire.assert_called_with(7, "worker", 30, HEAD, automatic="formatting", source_only=False, ai=False)
        self.assertEqual([c.args[0] for c in self.repair.call_args_list], ["repair", "verify"])
        self.review.assert_called_once_with(7, "worker", expected_run="run")

    def test_no_review_after_failed_verification_and_continue(self):
        self.args.limit = 2
        self.repair.side_effect = [self.repair.return_value, RuntimeError("bad build")]
        report = self.batch(order(1), order(2, "tests"))
        failed, tested = report["results"]
        self.assertEqual(report["status"], "needs_attention")
        self.assertEqual((failed["stage"], failed["status"], failed["patch"]), ("verify", "error", "fix"))
        self.assertEqual((tested["status"], tested["executed"]), ("not_reproduced", 4))
        self.review.assert_not_called()

    def test_negative_review_blocks_handoff(self):
        self.review.return_value.update(verdict="changes_requested", findings=[{"reason": "changed value"}])
        report = self.batch(order())
        self.assertEqual(report["status"], "needs_attention")
        self.assertEqual(report["results"][0]["status"], "changes_requested")

    def test_test_failure_and_changed_head_stop_without_repair(self):
        self.args.limit = 2
        self.test.side_effect = [dict(self.test.return_value, status="failed"), claims.Unavailable("head moved")]
        report = self.batch(order(1, "tests"), order(2, "tests"))
        self.assertEqual([r["status"] for r in report["results"]], ["tests_failed", "stopped"])
        self.repair.assert_not_called()
        self.review.assert_not_called()

    def test_format_only_requires_explicit_fork_and_never_tests_fork(self):
        self.args.numbers = [1, 2]
        self.args.allow_fork_format = True
        self.batch(order(1, "tests", fork=True), order(2, fork=True))
        self.acquire.assert_called_once_with(
            2, "worker", 30, HEAD, automatic="formatting", source_only=True, ai=False
        )
        self.test.assert_not_called()

    def test_pinned_repair_refuses_another_head_before_claiming(self):
        self.args.numbers = [1]
        self.args.head = BASE
        for preview in (True, False):
            self.args.dry_run = preview
            result = self.batch(order())
            self.assertEqual(result["status"], "needs_attention")
            self.assertIn("head changed", result["results"][0]["error"])
        self.acquire.assert_not_called()
        self.repair.assert_not_called()

    def test_preview_has_no_writes(self):
        self.args.dry_run = True
        result = self.batch(order())
        self.assertEqual(result["results"][0]["status"], "candidate")
        self.assertEqual(list(self.root.iterdir()), [])
        self.acquire.assert_not_called()

    def test_deduplicate_named_prs_and_isolate_fetch_errors(self):
        with (
            patch.object(github, "single_pr", side_effect=[RuntimeError("API timeout"), order(2)]) as single,
            patch.object(processing, "work_order", side_effect=lambda item: item),
        ):
            items = list(processing.candidates([1, 1, 2]))
        self.assertEqual(items[0]["status"], "error")
        self.assertEqual(items[1]["number"], 2)
        self.assertEqual(single.call_count, 2)

    def test_new_job_at_same_head_stops_processing(self):
        state = dict(
            number=1,
            head_sha=HEAD,
            kind="formatting",
            jobs=["old"],
            owner="worker",
            status="claimed",
            expires_at="2099-01-01T00:00:00+00:00",
        )
        with patch.object(claims, "current", return_value=(order(), BASE, "formatting")):
            with self.assertRaisesRegex(claims.Unavailable, "jobs changed"):
                claims.check_live(state)

    def test_failed_automatic_repair_needs_release_or_new_head_after_expiry(self):
        with claims.locked(1) as state:
            state.update(
                number=1,
                head_sha=HEAD,
                status="repair_failed",
                jobs=["job1"],
                expires_at="2000-01-01T00:00:00+00:00",
                owner="worker",
                worktree="tree",
            )
        with self.assertRaises(claims.Unavailable):
            claims.check_available(state, HEAD, True)
        claims.check_available(state, BASE, True)
        with self.assertRaises(claims.Unavailable):
            claims.release(1, "other")
        claims.check_available(claims.release(1, "worker"), HEAD, True)

    def test_interrupt_checkpoints_without_review(self):
        self.repair.side_effect = KeyboardInterrupt
        with self.assertRaises(KeyboardInterrupt):
            self.batch(order(1))
        [path] = self.root.glob("batches/*/report.json")
        data = json.loads(path.read_text())
        self.assertEqual(data["status"], "interrupted")
        self.assertEqual(data["results"][0]["stage"], "repair")
        self.assertEqual(data["results"][0]["status"], "interrupted")
        self.review.assert_not_called()


class ForkTests(LocalTest):
    def test_only_regular_small_java_inputs_allowed_before_checkout(self):
        for name, entry in [
            ("build.gradle", b""),
            ("data.txt", b""),
            (JAVA, b"120000 blob a 10\tfile\0"),
            (JAVA, b"100644 blob a 1000001\tfile\0"),
            (JAVA, b""),
        ]:
            with (
                self.subTest(name=name, entry=entry),
                patch.object(claims, "git", side_effect=[b"", b"", name.encode() + b"\0", entry]) as git,
            ):
                with self.assertRaises(claims.Unavailable):
                    claims.prepare(1, HEAD, BASE, self.root, source_only=True)
                self.assertNotIn("worktree", [c.args[1] for c in git.call_args_list])

    def test_standalone_formatting_never_loads_fork_wrapper_or_build(self):
        file = self.root / JAVA
        file.parent.mkdir(parents=True)
        file.write_bytes(b"class WorkerTest{}")
        (self.root / "gradlew").write_text("untrusted")

        def run(project, tasks, log, wrapper):
            self.assertEqual(tasks, ["spotlessJavaCheck"])
            self.assertEqual(wrapper, str(claims.ROOT / "gradlew"))
            self.assertFalse((project / "gradlew").exists())
            self.assertEqual((project / "src/0/WorkerTest.java").read_bytes(), file.read_bytes())
            self.assertFalse(project.is_relative_to(self.root))
            return 0

        with patch.object(repair, "gradle", side_effect=run):
            self.assertEqual(repair.format_sources(self.root, [JAVA], self.root / "log"), (0, {}))
        self.assertEqual(file.read_bytes(), b"class WorkerTest{}")


class ReviewTests(LocalTest):
    def test_review_rejects_changed_patch_even_when_artifact_is_also_changed(self):
        self.mock(claims, "check_live")
        self.mock(repair, "inspect_tree", return_value=[JAVA])
        self.mock(repair, "diff", return_value=b"changed")
        (self.root / "repair.patch").write_bytes(b"changed")
        (self.root / "verification.json").write_text("{}")
        with claims.locked(1) as state:
            state.update(
                number=1,
                status="verified",
                owner="worker",
                worktree=str(self.root),
                artifacts=str(self.root),
                expires_at="2099-01-01T00:00:00+00:00",
                files=[JAVA],
                patch_sha256=hashlib.sha256(b"verified").hexdigest(),
            )
        with self.assertRaisesRegex(RuntimeError, "changed since verification"):
            processing.review(1, "worker")
        self.assertFalse((self.root / "review.json").exists())

    def test_review_does_not_run_on_unverified_or_replaced_claim(self):
        with claims.locked(1) as state:
            state.update(
                number=1,
                status="repaired",
                artifacts="other",
                owner="worker",
                expires_at="2099-01-01T00:00:00+00:00",
            )
        with self.assertRaisesRegex(RuntimeError, "replaced"):
            processing.review(1, "worker", "run")
        with self.assertRaisesRegex(RuntimeError, "verified patch"):
            processing.review(1, "worker")

    def test_java_layout_preserves_literals_comments_and_operators(self):
        layout = reviewer.java_layout
        self.assertEqual(layout(b"assertEquals(x, y);"), layout(b"assertEquals(\n  x,\n  y);\n"))
        for before, after in [
            (b'"a b"', b'"ab"'),
            (b"// a b", b"// ab"),
            (b"i+ +j", b"i++j"),
            (b"assertTrue(ok);", b"assertTrue(true);"),
            (b"long value;", b"longvalue;"),
        ]:
            self.assertNotEqual(layout(before), layout(after))
        for literal in [b'"""x"""', b"\\u000a"]:
            with self.assertRaises(ValueError):
                layout(literal)

    def test_properties_preserve_continuations(self):
        body = b"key=value\\\n  more\n"
        self.assertEqual(reviewer.properties(b"# Title\n\n" + body), reviewer.properties(b"# Title\n" + body))
        self.assertNotEqual(reviewer.properties(body), reviewer.properties(body.replace(b"  ", b" ")))

    def test_import_needs_unique_target_and_no_other_edit(self):
        target = b"platform-sdk/example/src/main/java/types/Value.java\0"
        before = b"package demo;\n\nclass WorkerTest { Value field; }\n"
        after = before.replace(b"\n\n", b"\n\nimport types.Value;\n\n")
        with patch.object(reviewer, "git", side_effect=[target, b"package types;\n", target + target]):
            self.assertTrue(reviewer.review_import(self.root, HEAD, JAVA, before, after))
            self.assertFalse(reviewer.review_import(self.root, HEAD, JAVA, before, after))
            self.assertFalse(
                reviewer.review_import(self.root, HEAD, JAVA, before, after.replace(b"field", b"other"))
            )

    def test_import_inside_comment_is_not_a_repair(self):
        before = b"package demo;\n/*\n*/\nclass WorkerTest { Value field; }\n"
        after = before.replace(b"*/", b"import types.Value;\n*/")
        self.assertFalse(reviewer.review_import(self.root, HEAD, JAVA, before, after))

    def test_failed_verification_or_semantic_drift_blocks_even_with_matching_digest(self):
        path = self.root / JAVA
        path.parent.mkdir(parents=True)
        data = b"fixture diff"
        digest = hashlib.sha256(data).hexdigest()
        request = dict(
            number=1,
            head_sha=HEAD,
            base_sha=BASE,
            kind="formatting",
            worktree=str(self.root),
            artifacts=str(self.root),
            patch_sha256=digest,
            source_only=False,
        )
        for passed, value, expected in [
            (True, "x", "passed"),
            (True, "true", "changes_requested"),
            (False, "x", "changes_requested"),
        ]:
            path.write_text(f"assertTrue(\n  {value});")
            claims.save_json(
                self.root / "verification.json",
                dict(
                    number=1,
                    head_sha=HEAD,
                    files=[JAVA],
                    passed=passed,
                    diff_check=True,
                    tasks=["spotlessCheck"],
                    tests=[dict(status="passed", exit_code=0, executed=2, failed=0, missing=[])],
                    patch_sha256=digest,
                ),
            )
            with patch.object(
                reviewer,
                "git",
                side_effect=[
                    HEAD.encode(),
                    JAVA.encode() + b"\0",
                    b" M " + JAVA.encode() + b"\0",
                    b"assertTrue(x);",
                    b"",
                    data,
                ],
            ):
                self.assertEqual(reviewer.inspect(request)["verdict"], expected)


if __name__ == "__main__":
    unittest.main()
