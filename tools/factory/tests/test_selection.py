# SPDX-License-Identifier: Apache-2.0
"""Offline cases for test selection, evidence extraction and reporting."""

import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from tools.factory import diagnostics, github, selection, testing

APP = "hedera-node/hedera-app"
UNIT = APP + "/src/test/java/demo/WorkerTest.java"
HAPI = "hedera-node/test-clients/src/main/java/"
SCENARIO = "com.hedera.services.bdd.suites.clpr.StaggerSuite"
VALIDATION = "com.hedera.services.bdd.suites.validation.MultiNetworkValidationTest"
MULTI = ":test-clients:hapiTestClprMultinetwork"
OTTER = "platform-sdk/consensus-otter-tests/src/testOtter/java/org/hiero/otter/test/LargeStateTests.java"


def failure(task, *tests):
    return {"name": "CI test", "category": "tests", "gradle_tasks": [task], "failing_tests": list(tests)}


class SelectionTests(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.tree = Path(temp.name)
        (self.tree / "settings.gradle.kts").write_text('module("hedera-app") { artifact = "app" }')
        gradle = self.tree / selection.HAPI / "build.gradle.kts"
        gradle.parent.mkdir(parents=True)
        gradle.write_text('"hapiTestClprMultinetwork" to "MULTINETWORK"')
        self.paths = [UNIT, OTTER, *(HAPI + name.replace(".", "/") + ".java" for name in (SCENARIO, VALIDATION))]

    def plan(self, checks, scope=()):
        return selection.plan(self.tree, self.paths, scope, checks)

    def test_select_changed_and_failing_class_once(self):
        plan = self.plan([failure(":app:test", "demo.WorkerTest > testWorkerThread()")], [UNIT])
        self.assertEqual(len(plan["groups"]), 1)
        group = plan["groups"][0]
        self.assertEqual(group["task"], ":app:test")
        self.assertEqual(group["classes"], {"demo.WorkerTest": ["CI failure", "changed test"]})

    def test_changed_production_source_and_hapi_validation(self):
        result = self.plan([failure(MULTI, SCENARIO)], [APP + "/src/main/java/demo/Worker.java"])
        unit, hapi = result["groups"]
        self.assertEqual(unit["classes"], {"demo.WorkerTest": ["matching production source"]})
        self.assertEqual(hapi["family"], "hapi")
        self.assertEqual(set(hapi["classes"]), {SCENARIO, VALIDATION})

    def test_never_run_validation_without_scenario(self):
        result = self.plan([failure(MULTI, VALIDATION)])
        self.assertEqual(result["groups"], [])
        self.assertEqual(result["unresolved"], [VALIDATION])

    def test_reject_arbitrary_flags_unknown_tasks_and_nonexistent_classes(self):
        checks = [
            failure(":app:test --init-script bad", "demo.WorkerTest"),
            failure(":app:test", "*", "demo.NotTracked"),
            failure(":test-clients:hapiTestUnregistered", SCENARIO),
            failure(":consensus-otter-tests:testChaos", "org.hiero.otter.test.LargeStateTests"),
            failure(":app:test"),
        ]
        plan = self.plan(checks)
        self.assertEqual(plan["groups"], [])
        self.assertEqual(len(plan["unresolved"]), 6)

    def test_otter_tasks_keep_environment(self):
        for task in ("testTurtle", "testContainer", "testOtter"):
            full = ":consensus-otter-tests:" + task
            plan = self.plan([failure(full, "org.hiero.otter.test.LargeStateTests")], [OTTER])
            self.assertEqual([g["task"] for g in plan["groups"]], [full])
            self.assertEqual(plan["groups"][0]["family"], "otter")

    def test_unit_rerun_requires_matching_junit_cases(self):
        group = self.plan([], [UNIT])["groups"][0]
        log = self.tree / "gradle.log"
        with patch.object(testing.repair, "gradle", return_value=0) as gradle:
            result = testing.run_group(self.tree, group, log)
            self.assertEqual(result["status"], "inconclusive")
            gradle.assert_called_once_with(self.tree, [":app:test", "--rerun", "--tests", "demo.WorkerTest"], log)
        with patch.object(testing.repair, "gradle", return_value=1):
            self.assertEqual(testing.run_group(self.tree, group, log)["status"], "build_error")

    def test_junit_counts_skips_failures_and_missing_classes(self):
        xml = self.tree / "TEST-example.xml"
        xml.write_text("""<testsuite>
          <testcase classname="A" name="ok"/>
          <testcase classname="B" name="disabled"><skipped/></testcase>
          <testcase classname="C" name="ledgerB logs"><failure type="AssertionError">Node 'node4' did not reach status within PT5M</failure></testcase>
        </testsuite>""")
        result = diagnostics.junit(self.tree, 0, ["A", "B", "C"])
        self.assertEqual((result["executed"], result["failed"], result["skipped"]), (2, 1, 1))
        self.assertEqual(result["missing"], ["B"])
        self.assertEqual(result["diagnostics"][0]["node"], "node4")
        self.assertEqual(diagnostics.junit(self.tree, xml.stat().st_mtime_ns + 1, ["A"])["executed"], 0)

    def test_reject_malformed_xml_and_doctype(self):
        for data in (b"<testsuite>", b'<!DOCTYPE test [<!ENTITY e "x">]><testsuite/>'):
            (self.tree / "TEST-x.xml").write_bytes(data)
            self.assertTrue(diagnostics.junit(self.tree, 0, ["A"])["invalid_report"])

    def test_plan_cannot_run_build(self):
        state = {
            "number": 1,
            "worktree": str(self.tree),
            "artifacts": str(self.tree),
            "scope": [UNIT],
            "kind": "tests",
            "head_sha": "a" * 40,
            "attempts": 0,
        }
        with (
            patch.object(testing.claims, "locked") as locked,
            patch.object(testing.claims, "check_owner"),
            patch.object(testing, "clean_claim", return_value=[]),
            patch.object(testing.claims, "git", return_value=(UNIT + "\0").encode()),
            patch.object(testing.repair, "gradle") as gradle,
        ):
            locked.return_value.__enter__.return_value = state
            self.assertEqual(testing.execute(1, "worker", preview=True)["status"], "planned")
            gradle.assert_not_called()
            self.assertEqual(state["attempts"], 0)
            self.assertTrue((self.tree / "test-plan.json").is_file())

    def test_history_matches_other_jobs_only(self):
        job = {"url": "current", "diagnostics": [{"class": "WorkerTest", "symptom": "timeout"}]}
        directory = self.tree / "current"
        old = self.tree / "previous"
        old.mkdir()
        (old / "test-plan.json").write_text(json.dumps({"ci": [job, dict(job, url="earlier")]}))
        findings = testing.history(directory, [job])
        self.assertEqual(findings[0]["jobs"], ["current", "earlier"])
        self.assertEqual(testing.history(directory, []), [])

    def test_fresh_ci_replaces_old_evidence_during_execution(self):
        state = {
            "number": 1,
            "worktree": str(self.tree),
            "artifacts": str(self.tree),
            "scope": [UNIT],
            "kind": "tests",
            "head_sha": "a" * 40,
            "attempts": 0,
        }
        first = dict(failure(":app:test", "demo.WorkerTest"), url="first")
        with (
            patch.object(testing.claims, "locked") as locked,
            patch.object(testing.claims, "check_owner"),
            patch.object(testing, "clean_claim", side_effect=[[first], [dict(first, url="next")]]),
            patch.object(testing.github, "log_hints", return_value={}),
            patch.object(testing.claims, "git", return_value=(UNIT + "\0").encode()),
            patch.object(testing, "run_group", return_value={"status": "passed"}),
        ):
            locked.return_value.__enter__.return_value = state
            with self.assertRaisesRegex(RuntimeError, "CI jobs changed"):
                testing.execute(1, "worker")
            self.assertEqual(state["status"], "test_incomplete")
            self.assertEqual(json.loads((self.tree / "tests-1.json").read_text())["status"], "incomplete")


class EvidenceTests(unittest.TestCase):
    def test_distinct_hapi_failure_and_validation_symptoms(self):
        raw = """bdd.StaggerSuite > display name ✘ nodesTakeTurns (2m 29s)
org.opentest4j.AssertionFailedError: The stopped node cannot have submitted it
at app/module/bdd.StaggerSuite.lambda$foo$0(StaggerSuite.java:221)
bdd.MultiNetworkValidationTest > logsAndStreamsAreValid() > ledgerA,ledgerB ✘ ledgerB logs (5m)
org.opentest4j.AssertionFailedError: Node 'node4' did not reach status any of [ACTIVE] within PT5M
Final status: NodeStatus[lastAttempt=StatusLookupAttempt[source=APPLICATION_LOG, status=ACTIVE, failureReason=null], grpcStatus=DOWN]
bdd.MultiNetworkValidationTest > logsAndStreamsAreValid() > ledgerA,ledgerB ✘ ledgerB streams (5m)
org.opentest4j.AssertionFailedError: Node 'node4' did not reach status any of [ACTIVE] within PT5M
sensitive text must not be copied"""
        hints = github.parse_hints(raw.encode().splitlines())
        first, logs, streams = hints["diagnostics"]
        self.assertEqual(first["method"], "nodesTakeTurns")
        self.assertEqual(first["location"], "StaggerSuite.java:221")
        self.assertEqual(logs["symptom"], "node readiness timeout")
        self.assertEqual((logs["grpc"], logs["observed_status"], logs["timeout"]), ("DOWN", "ACTIVE", "PT5M"))
        self.assertEqual(streams["validation"], "streams")
        self.assertNotIn("sensitive", json.dumps(hints))

    def test_otter_seed_round_and_recurrence(self):
        raw = """org.hiero.otter.test.LargeStateTests > largeRestartTest(TestEnvironment) ✘ largeRestartTest (7.1s)
java.lang.AssertionError: Unexpected exception in wiring framework
Unable to write signed state to disk for round 364 to build/turtle/LargeStateTests/largeRestartTest/node-0/data
Random seed: -5389831597374953501L"""
        hints = github.parse_hints(raw.encode().splitlines())
        item = hints["diagnostics"][0]
        self.assertEqual((item["method"], item["environment"]), ("largeRestartTest", "turtle"))
        self.assertEqual((item["round"], item["node"], item["seed"]), ("364", "node-0", "-5389831597374953501"))
        self.assertEqual(item["symptom"], "signed state write failed")
        a = dict(hints, url="job1")
        b = dict(hints, url="job2", diagnostics=[dict(item, seed="42", round="366")])
        self.assertEqual(diagnostics.recurring([a, a]), [])
        self.assertEqual(diagnostics.recurring([a, b])[0]["jobs"], ["job1", "job2"])

    def test_unit_failure_evidence(self):
        item = diagnostics.detail(
            "demo.WorkerTest",
            [
                "org.mockito.exceptions.verification.TooFewActualInvocations:",
                "Wanted 2 times:",
                "at demo.Main.run(Main.java:44)",
                "But was 1 time:",
                "at demo.WorkerTest.test(WorkerTest.java:1057)",
            ],
        )
        self.assertEqual((item["expected_calls"], item["actual_calls"]), ("2", "1"))
        self.assertEqual(item["location"], "WorkerTest.java:1057")
