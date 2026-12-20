# SPDX-License-Identifier: Apache-2.0
"""Temporary fixtures for local leases, repair strategies and verification."""

import json
import shutil
import subprocess
import tempfile
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest.mock import patch

from tools.factory import claims, github, repair

HEAD = "a" * 40
BASE = "b" * 40
FILE = "node/previewnet/application.properties"
BEFORE = b"# License\n\n# Previewnet\nclpr.enabled=true\n"
AFTER = BEFORE.replace(b"\n\n", b"\n")
LOG = f"""Execution failed for task ':spotlessMiscCheck'.
> The following files had format violations:
      {FILE}
          @@ -1,5 +1,4 @@
"""


class Fixture(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.tree = self.root / "repo"
        self.tree.mkdir()
        self.log = self.root / "reproduce.log"

    def write(self, path, data):
        dest = self.tree / path
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
        return dest

    def patched(self, target, attr, **kwargs):
        obj = patch.object(target, attr, **kwargs)
        self.addCleanup(obj.stop)
        return obj.start()


class ClaimTests(Fixture):
    def setUp(self):
        super().setUp()
        self.patched(claims, "common_dir", return_value=self.root)
        self.patched(claims, "OUTPUT", new=self.root)
        self.patched(claims, "TREES", new=self.root / "trees")
        self.prepare = self.patched(claims, "prepare", return_value=[FILE])
        self.current = self.patched(claims, "current", return_value=({"head_sha": HEAD}, BASE, "formatting"))

    def test_contention_and_release(self):
        with claims.locked(10):
            with self.assertRaisesRegex(claims.Unavailable, "busy"):
                claims.acquire(10, "worker", 30)
        first = claims.acquire(10, "worker", 30)
        with self.assertRaisesRegex(claims.Unavailable, "claimed"):
            claims.acquire(10, "other", 30)
        with self.assertRaisesRegex(claims.Unavailable, "held"):
            claims.release(10, "other")
        claims.release(10, "worker")
        second = claims.acquire(10, "other", 30)
        self.assertNotEqual(first["worktree"], second["worktree"])
        self.assertEqual(self.prepare.call_count, 2)

    def test_expired_lease_never_reuses_a_tree(self):
        first = claims.acquire(1, "one", 30)
        future = datetime.now(timezone.utc) + timedelta(hours=1)
        with patch.object(claims, "now", return_value=future):
            with self.assertRaisesRegex(claims.Unavailable, "expired"):
                claims.check_owner(first, 1, "one")
            second = claims.acquire(1, "two", 30)
            self.assertNotEqual(second["worktree"], first["worktree"])

    def test_next_skips_unsupported_closed_stale_and_busy(self):
        claims.acquire(4, "other", 30)
        items = [
            dict(
                number=n,
                head_sha=HEAD if n != 3 else BASE,
                fork=False,
                draft=False,
                actions=[{"kind": "review" if n == 1 else "formatting"}],
            )
            for n in range(1, 6)
        ]
        path = self.root / "queue.json"
        claims.save_json(path, {"repository": github.REPO, "schema_version": 1, "queue": items})
        self.current.side_effect = [github.NotOpen("closed")] + [self.current.return_value] * 3
        self.assertEqual(claims.claim(None, "worker", 60, path)["number"], 5)

    def test_new_head_invalidates_claim(self):
        first = claims.acquire(1, "one", 30)
        self.current.return_value = ({"head_sha": "c" * 40}, BASE, "formatting")
        with self.assertRaisesRegex(claims.Unavailable, "changed"):
            claims.check_live(first)
        second = claims.acquire(1, "two", 30)
        self.assertNotEqual(first["worktree"], second["worktree"])

    def test_verified_head_not_redispatched_from_snapshot(self):
        claims.acquire(1, "one", 30)
        with claims.locked(1) as state:
            state["status"] = "verified"
        future = datetime.now(timezone.utc) + timedelta(hours=1)
        with patch.object(claims, "now", return_value=future):
            with self.assertRaisesRegex(claims.Unavailable, "verified"):
                claims.acquire(1, "two", 30, HEAD)

    def test_reject_queue_without_expected_head(self):
        path = self.root / "queue.json"
        entry = {"number": 2, "fork": False, "draft": False, "actions": [{"kind": "compile"}], "head_sha": None}
        claims.save_json(path, {"repository": github.REPO, "schema_version": 1, "queue": [entry]})
        with self.assertRaisesRegex(RuntimeError, "Invalid PR"):
            claims.claim(None, "worker", 30, path)
        self.prepare.assert_not_called()


class StrategyTests(Fixture):
    def test_staged_untracked_and_unrelated_modifications_are_rejected(self):
        self.write(".git", b"gitdir: fixture")
        state = {"worktree": str(self.tree), "head_sha": HEAD, "scope": [FILE]}
        self.patched(claims, "common_dir", return_value=self.root)
        for entry in (f"M  {FILE}", "?? untracked", " M unrelated"):
            with (
                self.subTest(entry=entry),
                patch.object(repair, "git", side_effect=[b"HEAD", HEAD.encode(), (entry + "\0").encode()]),
            ):
                with self.assertRaisesRegex(RuntimeError, "Unexpected"):
                    repair.inspect_tree(state)

    def test_reject_build_changes_before_checkout(self):
        with patch.object(claims, "git", side_effect=[b"", b"", b"gradle/wrapper/gradle-wrapper.jar\0"]) as git:
            with self.assertRaisesRegex(claims.Unavailable, "build"):
                claims.prepare(1, HEAD, BASE, self.tree)
        self.assertEqual(git.call_count, 3)

    def test_fork_and_draft_are_ineligible(self):
        for flag in ("fork", "draft"):
            order = {"fork": False, "draft": False, flag: True}
            with (
                patch.object(github, "single_pr", return_value={}),
                patch.object(claims, "work_order", return_value=order),
            ):
                with self.assertRaises(claims.Unavailable):
                    claims.current(1)

    def test_spotless_uses_only_reported_in_scope_outputs(self):
        self.log.write_text(LOG)
        for name in (FILE, "other.properties"):
            self.write(name, BEFORE)
            self.write("build/spotless-clean/spotlessMisc/" + name, AFTER)
        self.assertEqual(repair.formatted_files(self.tree, [FILE, "other.properties"], self.log), {FILE: AFTER})
        self.assertEqual(repair.formatted_files(self.tree, ["other.properties"], self.log), {})
        self.assertEqual((self.tree / FILE).read_bytes(), BEFORE)

    def test_refuse_property_changes_and_symlinks(self):
        self.log.write_text(LOG)
        self.write(FILE, BEFORE)
        output = self.write("build/spotless-clean/spotlessMisc/" + FILE, AFTER.replace(b"true", b"false"))
        with self.assertRaisesRegex(RuntimeError, "definitions"):
            repair.formatted_files(self.tree, [FILE], self.log)
        output.unlink()
        output.symlink_to(self.log)
        self.assertEqual(repair.formatted_files(self.tree, [FILE], self.log), {})

    @unittest.skipUnless(shutil.which("javac"), "requires javac")
    def test_missing_import_with_real_compiler(self):
        name = "module/src/main/java/example/Example.java"
        source = self.write(name, b"package example;\n\nclass Example { Value field; }\n")
        value = self.write("module/src/main/java/types/Value.java", b"package types;\npublic class Value {}\n")
        command = ["javac", "-J-Duser.language=en", "-proc:none", "-d", str(self.root), str(source), str(value)]
        failure = subprocess.run(command, capture_output=True)
        self.assertNotEqual(failure.returncode, 0)
        self.log.write_bytes(failure.stderr)
        changes = repair.missing_imports(self.tree, [name], self.log)
        self.assertIn(b"import types.Value;", changes[name])
        self.write("module/src/main/java/another/Value.java", b"package another;\npublic class Value {}\n")
        self.assertEqual(repair.missing_imports(self.tree, [name], self.log), {})
        source.write_bytes(changes[name])
        subprocess.run(command, check=True)


class WorkflowTests(Fixture):
    def setUp(self):
        super().setUp()
        self.source = self.write(FILE, BEFORE)
        self.write("build/spotless-clean/spotlessMisc/" + FILE, AFTER)
        self.state = {
            "status": "claimed",
            "scope": [FILE],
            "kind": "formatting",
            "attempts": 0,
            "head_sha": HEAD,
            "number": 28830,
        }
        self.patched(claims, "check_live")
        self.patched(
            repair, "inspect_tree", side_effect=lambda tree: [] if self.source.read_bytes() == BEFORE else [FILE]
        )
        self.patched(repair, "diff", side_effect=lambda tree: self.source.read_bytes())
        self.git = self.patched(repair, "git")
        self.gradle = self.patched(repair, "gradle", side_effect=self.build)

    def build(self, tree, tasks, log):
        self.assertEqual(tasks, ["spotlessCheck"])
        log.write_text(LOG)
        return int(self.source.read_bytes() != AFTER)

    def test_reproduce_patch_and_verify(self):
        repair.repair(self.state, self.tree, self.root)
        self.assertEqual(self.state["status"], "repaired")
        self.assertEqual(self.source.read_bytes(), AFTER)
        repair.verify(self.state, self.tree, self.root)
        self.assertEqual(self.state["status"], "verified")
        self.assertTrue(json.loads((self.root / "verification.json").read_text())["passed"])
        self.git.assert_called_once_with(self.tree, "diff", "--check", "HEAD", "--")

    def test_reject_dirty_checkout(self):
        self.source.write_bytes(b"existing work")
        with self.assertRaisesRegex(RuntimeError, "clean"):
            repair.repair(self.state, self.tree, self.root)
        self.gradle.assert_not_called()
        self.assertEqual(self.source.read_bytes(), b"existing work")

    def test_stale_during_build(self):
        claims.check_live.side_effect = claims.Unavailable("changed")
        with self.assertRaisesRegex(claims.Unavailable, "changed"):
            repair.repair(self.state, self.tree, self.root)
        self.assertEqual(self.source.read_bytes(), BEFORE)

    def test_no_fix_for_passing_baseline_and_bounded_retries(self):
        self.gradle.side_effect = None
        self.gradle.return_value = 0
        for _ in range(2):
            with self.assertRaisesRegex(RuntimeError, "did not reproduce"):
                repair.repair(self.state, self.tree, self.root)
        with self.assertRaisesRegex(RuntimeError, "attempt limit"):
            repair.repair(self.state, self.tree, self.root)
        self.assertEqual(self.source.read_bytes(), BEFORE)

    def test_reject_drift_before_verification(self):
        repair.repair(self.state, self.tree, self.root)
        self.source.write_bytes(b"different edit")
        with self.assertRaisesRegex(RuntimeError, "no longer matches"):
            repair.verify(self.state, self.tree, self.root)
        self.assertEqual(self.gradle.call_count, 1)

    def test_reject_drift_during_verification(self):
        repair.repair(self.state, self.tree, self.root)

        def change_during_build(*args):
            self.source.write_bytes(b"unplanned edit")
            return 0

        self.gradle.side_effect = change_during_build
        with self.assertRaisesRegex(RuntimeError, "no longer matches"):
            repair.verify(self.state, self.tree, self.root)
        self.assertFalse(json.loads((self.root / "verification.json").read_text())["passed"])

    def test_failing_build_keeps_patch_and_records_failure(self):
        repair.repair(self.state, self.tree, self.root)
        self.gradle.side_effect = None
        self.gradle.return_value = 1
        with self.assertRaisesRegex(RuntimeError, "verification failed"):
            repair.verify(self.state, self.tree, self.root)
        self.assertEqual(self.state["status"], "verification_failed")
        self.assertFalse(json.loads((self.root / "verification.json").read_text())["passed"])
        self.assertEqual(self.source.read_bytes(), AFTER)
