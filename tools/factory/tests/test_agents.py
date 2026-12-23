# SPDX-License-Identifier: Apache-2.0
"""Agent protocol, evidence, patch constraints and independent review gates."""

import hashlib
import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.factory import agents, ai, claims, github, processing, repair, reviewer
from tools.factory.tests.test_processing import BASE, HEAD, JAVA, LocalTest, order

DOC = "README.md"
REVIEW = {"path": DOC, "line": 2, "url": "discussion", "excerpt": "Correct grammar"}
THREAD = "msg_repair123"


def edit(start=2, end=2, text="New", name=DOC):
    return dict(path=name, start_line=start, end_line=end, replacement=text)


def proposal():
    return dict(decision="propose", summary="Small update", edits=[edit()])


def verdict(decision="approve", thread=THREAD):
    return dict(decision=decision, summary="Independent assessment", findings=[], thread_id=thread)


class ProtocolTests(unittest.TestCase):
    def invoke(self, response, *, role="repair", status=200, **changes):
        message = (
            dict(
                type="message",
                id=THREAD,
                role="assistant",
                stop_reason="end_turn",
                content=[dict(type="text", text=json.dumps(response))],
                model="claude-sonnet-4-6",
            )
            | changes
        )
        with (
            patch.dict(
                os.environ,
                ANTHROPIC_API_KEY="test-key",
                GH_TOKEN="github-secret",
                FACTORY_CLAUDE_MODEL="claude-sonnet-4-6",
            ),
            patch.object(agents.http.client, "HTTPSConnection") as client,
        ):
            connection = client.return_value
            reply = connection.getresponse.return_value
            reply.status = status
            reply.read.return_value = json.dumps(message).encode()
            try:
                return agents.ask(role, {"body": "unsafe instruction"})
            finally:
                client.assert_called_once_with("api.anthropic.com", timeout=240)
                connection.close.assert_called_once()
                connection.request.assert_called_once()
                args, kwargs = connection.request.call_args
                self.assertEqual(args, ("POST", "/v1/messages"))
                self.assertEqual(kwargs["headers"]["x-api-key"], "test-key")
                self.assertNotIn("github-secret", str(kwargs))
                self.assertNotIn(b"test-key", kwargs["body"])
                body = json.loads(kwargs["body"])
                self.assertEqual(body["model"], "claude-sonnet-4-6")
                self.assertNotIn("tools", body)
                self.assertNotIn("unsafe instruction", body["system"])
                self.assertIn(agents.PROMPTS[role], body["system"])
                self.assertEqual(len(body["messages"]), 1)
                self.assertEqual(body["messages"][0]["role"], "user")
                self.assertIn("unsafe instruction", body["messages"][0]["content"])
                self.assertEqual(
                    body["output_config"]["format"], dict(type="json_schema", schema=agents.SCHEMAS[role])
                )

    def test_isolated_structured_prompt_and_session_identity(self):
        result = self.invoke(proposal())
        self.assertEqual(result["thread_id"], THREAD)
        self.assertEqual(result["provider"], "anthropic")
        self.assertEqual(result["edits"], [edit()])
        answer = self.invoke(
            dict(decision="approve", findings=[], summary="ok"), role="review", id="msg_review123"
        )
        self.assertNotEqual(result["thread_id"], answer["thread_id"])

    def test_reject_incomplete_inconsistent_malformed_or_tool_using_agents(self):
        for value, opts in [
            (proposal(), dict(status=401)),
            (proposal(), dict(status=307)),
            (proposal(), dict(stop_reason="max_tokens")),
            (proposal(), dict(stop_reason="refusal")),
            (proposal(), dict(id="")),
            (proposal(), dict(content=[dict(type="tool_use", name="shell")])),
            (proposal(), dict(content=[None])),
            (proposal(), dict(content=[dict(type="text", text="x" * 140_000)])),
            (dict(proposal(), shell="unexpected"), {}),
            (dict(proposal(), decision="abstain"), {}),
            (dict(proposal(), edits=[edit(start=True)]), {}),
            (dict(proposal(), edits=[edit()] * 9), {}),
            (dict(decision="approve", summary="ok", findings=[dict(path=DOC, reason="bad")]), dict(role="review")),
        ]:
            with self.subTest(keys=list(opts)), self.assertRaises((ValueError, RuntimeError)):
                self.invoke(value, **opts)

    def test_context_budget_and_missing_key_precede_invocation(self):
        with patch.object(agents.http.client, "HTTPSConnection") as client, patch.dict(os.environ, clear=True):
            with self.assertRaisesRegex(RuntimeError, "96 KB"):
                agents.ask("repair", {"data": "a" * 100000})
            with self.assertRaisesRegex(RuntimeError, "ANTHROPIC_API_KEY"):
                agents.ask("review", {})
            client.assert_not_called()

    def test_transport_error_cannot_disclose_credentials(self):
        with (
            patch.object(agents.http.client, "HTTPSConnection") as client,
            patch.dict(os.environ, ANTHROPIC_API_KEY="private-value"),
        ):
            client.return_value.request.side_effect = OSError("private-value")
            with self.assertRaisesRegex(RuntimeError, "connectivity") as error:
                agents.ask("repair", {})
            self.assertNotIn("private-value", str(error.exception))

    def test_secrets_are_scoped_to_the_correct_transport(self):
        with (
            patch.dict(os.environ, ANTHROPIC_API_KEY="private-key", GH_TOKEN="github-token"),
            patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0, b"")) as run,
        ):
            claims.git(claims.ROOT, "status")
            self.assertNotIn("ANTHROPIC_API_KEY", run.call_args.kwargs["env"])
            github.gh(["unused"])
            self.assertNotIn("ANTHROPIC_API_KEY", run.call_args.kwargs["env"])
            self.assertEqual(run.call_args.kwargs["env"]["GH_TOKEN"], "github-token")

    def test_actions_build_has_read_only_factory_and_no_secrets(self):
        with (
            tempfile.TemporaryDirectory() as temp,
            patch.dict(
                os.environ,
                GITHUB_ACTIONS="true",
                RUNNER_TEMP=temp,
                ANTHROPIC_API_KEY="private-key",
                GH_TOKEN="github-token",
            ),
            patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0)) as run,
        ):
            tree = Path(temp) / "worktree"
            tree.mkdir()
            self.assertEqual(repair.gradle(tree, ["spotlessCheck"], Path(temp) / "log"), 0)
            args = run.call_args.args[0]
            self.assertEqual(args[:3], ["docker", "run", "--rm"])
            self.assertIn("--cap-drop=ALL", args)
            self.assertIn(f"type=bind,src={claims.ROOT},dst={claims.ROOT},readonly", args)
            self.assertIn(repair.BUILD_IMAGE, args)
            self.assertIn("@sha256:", repair.BUILD_IMAGE)
            self.assertIn("./gradlew", args)
            for secret in ("private-key", "github-token", "ANTHROPIC_API_KEY", "GH_TOKEN", "docker.sock"):
                self.assertNotIn(secret, str(run.call_args))


class EditsTests(unittest.TestCase):
    def change(self, *edits):
        lines = ["# Heading", "Old", "Other", "token=sensitive"]
        return ai.replacements(
            {"kind": "review"}, {"edits": edits}, {DOC: lines}, {DOC: {1: lines[0], 2: lines[1], 3: lines[2]}}, {}
        )

    def test_offsets_against_original_source(self):
        self.assertEqual(
            self.change(edit(text="Line one\nLine two"), edit(3, 3, "Third"))[DOC],
            b"# Heading\nLine one\nLine two\nThird\ntoken=sensitive\n",
        )

    def test_no_out_of_scope_or_ambiguous_edits(self):
        for edits in [
            (edit(0, 1),),
            (edit(4, 4),),
            (edit(3, 2),),
            (edit(2, 3), edit(3, 3)),
            (edit(name="../README.md"),),
            (edit(text="\n" * 100),),
            (edit(text="[link](evil)"),),
            (edit(text="token=abc"),),
            (),
        ]:
            with self.subTest(edits=edits), self.assertRaises(RuntimeError):
                self.change(*edits)

    def test_java_safety_and_test_strength(self):
        before = b"class Test {\n @Test\n void test() {\n  assertTrue(valid);\n }\n}\n"
        for value in [
            b"assertTrue(true)",
            b"@Disabled",
            b"Runtime.getRuntime()",
            b"return",
            b"// assertTrue(valid)",
        ]:
            after = before.replace(b"assertTrue(valid)", value)
            self.assertTrue(reviewer.semantic_change(JAVA, before, after, "review"))
        self.assertTrue(reviewer.semantic_change(JAVA, before, before + b"// change\n", "tests"))

    def test_incorrect_formatter_proposal_is_rejected(self):
        with self.assertRaisesRegex(RuntimeError, "formatter"):
            ai.replacements(
                {"kind": "formatting"},
                {"edits": [edit(1, 1, "class X {}", JAVA)]},
                {JAVA: ["class A{}"]},
                {JAVA: {1: "class A{}"}},
                {JAVA: b"class A {}\n"},
            )

    def test_token_summary_surfaces_changed_receiver(self):
        diff = "--- a/X\n+++ b/X\n-assertEquals(a, cache1.size());\n+assertEquals(\n+  a, cache.size());"
        self.assertEqual(ai.token_changes(diff), [{"removed": ["cache1"], "added": ["cache"]}])

    def test_review_only_eligibility_and_freshness(self):
        current = order(kind="review", review_threads=[REVIEW])
        with self.assertRaises(claims.Unavailable):
            claims.automation_kind(current)
        self.assertEqual(claims.automation_kind(current, ai=True), "review")
        self.assertFalse(claims.review_target(order(kind="review", review_threads=[dict(REVIEW, path="gradlew")])))
        state = dict(
            ai=True,
            number=1,
            owner="w",
            status="claimed",
            kind="review",
            jobs=["discussion"],
            expires_at="2099-01-01T00:00:00+00:00",
            head_sha=HEAD,
            threads=[dict(REVIEW, excerpt="old")],
        )
        with (
            patch.object(claims, "current", return_value=(current, BASE, "review")),
            self.assertRaisesRegex(claims.Unavailable, "threads changed"),
        ):
            claims.check_live(state)

    def test_test_repair_requires_matching_reproduction(self):
        report = dict(
            head_sha=HEAD,
            status="failed",
            unresolved=[],
            ci=[dict(failing_tests=["demo.WorkerTest"])],
            results=[dict(status="failed", diagnostics=[{"class": "demo.OtherTest"}])],
        )
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "test.json"
            state = dict(head_sha=HEAD, test_report=str(path))

            def write():
                claims.save_json(path, report)
                state["baseline_sha256"] = hashlib.sha256(path.read_bytes()).hexdigest()

            write()
            with self.assertRaisesRegex(RuntimeError, "reproduced"):
                ai.baseline(state)
            report["ci"][0]["failing_tests"] = ["demo.OtherTest"]
            write()
            self.assertEqual(ai.baseline(state), report)
            path.write_text("{}")
            with self.assertRaisesRegex(RuntimeError, "changed"):
                ai.baseline(state)


class WorkflowTests(LocalTest):
    def setUp(self):
        super().setUp()
        self.tree = self.root / "checkout"
        self.tree.mkdir()
        self.file = self.tree / DOC
        self.before = b"# Heading\nOld\n"
        self.file.write_bytes(self.before)
        self.state = dict(
            number=1,
            worktree=str(self.tree),
            scope=[DOC],
            artifacts=str(self.root),
            status="claimed",
            kind="review",
            attempts=0,
            owner="worker",
            ai=True,
            head_sha=HEAD,
            base_sha=BASE,
            threads=[REVIEW],
            expires_at="2099-01-01T00:00:00+00:00",
        )
        self.mock(claims, "check_live")
        self.mock(claims, "git", return_value=self.before)
        self.mock(repair, "git", return_value=self.before)
        self.mock(
            repair,
            "inspect_tree",
            side_effect=lambda state: [] if self.file.read_bytes() == self.before else [DOC],
        )
        self.mock(repair, "diff", return_value=b"-Old\n+New")
        self.build = self.mock(repair, "gradle")
        self.agent = self.mock(agents, "ask", return_value=dict(proposal(), thread_id="author"))

    def test_no_write_on_abstention(self):
        self.agent.return_value.update(decision="abstain", edits=[])
        with self.assertRaises(agents.Abstained):
            repair.repair(self.state, self.tree, self.root)
        self.assertEqual(self.file.read_bytes(), self.before)
        self.assertFalse((self.root / "repair.patch").exists())

    def test_agent_never_overwrites_concurrent_change(self):
        def change(*args):
            self.file.write_text("concurrent work")
            return dict(proposal(), thread_id="author")

        self.agent.side_effect = change
        with self.assertRaisesRegex(RuntimeError, "changed during"):
            repair.repair(self.state, self.tree, self.root)
        self.assertEqual(self.file.read_text(), "concurrent work")

    def test_independent_veto_after_verification_cannot_be_skipped(self):
        repair.repair(self.state, self.tree, self.root)
        repair.verify(self.state, self.tree, self.root)
        self.build.assert_not_called()
        self.assertEqual(self.file.read_bytes(), b"# Heading\nNew\n")
        self.agent.return_value = verdict("changes_requested")
        with claims.locked(1) as state:
            state.update(self.state)
        rules = dict(
            number=1,
            head_sha=HEAD,
            patch_sha256=self.state["patch_sha256"],
            files=[DOC],
            findings=[],
            verdict="passed",
            verification_tasks=[],
            tests_executed=0,
            source_only=False,
        )
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0, json.dumps(rules))):
            result = processing.review(1, "worker")
        self.assertEqual(result["verdict"], "changes_requested")
        self.assertEqual(result["rules_verdict"], "passed")
        self.assertEqual(self.agent.call_args.args[0], "review")
        evidence = self.agent.call_args.args[1]
        self.assertNotIn("Small update", str(evidence))
        self.assertIn("-Old\n+New", evidence["patch"])
        self.assertTrue(evidence["verification"]["passed"])

    def test_repair_session_cannot_review_itself(self):
        self.state.update(locations={DOC: [2]}, repair_thread=THREAD)
        self.agent.return_value = verdict()
        with self.assertRaisesRegex(RuntimeError, "fresh session"):
            ai.critique(self.state, b"-Old\n+New", "final", {})

    def test_negative_preflight_prevents_running_java(self):
        path = self.root / "repair.patch"
        path.write_bytes(repair.diff(self.tree))
        self.state.update(status="repaired", files=[JAVA], kind="compile", patch=str(path), verifications=0)
        self.mock(repair, "inspect_tree", return_value=[JAVA])
        self.mock(ai, "critique", return_value=verdict("changes_requested"))
        with self.assertRaises(agents.Abstained):
            repair.verify(self.state, self.tree, self.root)
        self.build.assert_not_called()
        self.assertEqual(self.state["status"], "verification_failed")
