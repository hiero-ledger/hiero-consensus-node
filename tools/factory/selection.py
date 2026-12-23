# SPDX-License-Identifier: Apache-2.0
"""Select exact classes from the pinned checkout, using CI evidence and the PR diff."""

import re
from pathlib import Path

from . import claims
from .diagnostics import family

SOURCE = re.compile(
    r"([\w/-]+)/src/(main|test|testIntegration|testOtter|testChaos|testFalcon)/java/"
    r"([A-Za-z_]\w*(?:/[A-Za-z_]\w*)*)\.java"
)
OTTER = "platform-sdk/consensus-otter-tests"
HAPI = "hedera-node/test-clients"


def plan(tree, paths, scope, checks):
    settings = (tree / "settings.gradle.kts").read_text()
    aliases = dict(re.findall(r'module\("([\w-]+)"\)\s*\{\s*artifact\s*=\s*"([\w-]+)"', settings))
    hapi = tree / HAPI / "build.gradle.kts"
    hapi_tasks = (
        set(re.findall(r'"(hapiTest[A-Za-z0-9]+)"\s+to\s+"', hapi.read_text())) if hapi.exists() else set()
    )
    hapi_tasks.update({"testEmbedded", "testRepeatable", "testSubprocess", "testSubprocessConcurrent"})
    sources = {}
    groups = {}
    unresolved = []
    changed = set(scope)
    for path in paths:
        match = SOURCE.fullmatch(path)
        if not match:
            continue
        folder, source, package_path = match.groups()
        module = aliases.get(Path(folder).name, Path(folder).name)
        suite = package_path.replace("/", ".")
        if source == "main" and folder != HAPI:
            continue
        task = source
        if folder == HAPI:
            task = "unitTest" if source == "test" else None
        if source in {"testOtter", "testFalcon", "testChaos"} and folder != OTTER:
            continue
        sources.setdefault(suite, []).append((path, folder, module, task))

    def select(entry, suite, task, reason):
        _, folder, module, _ = entry
        name = f":{module}:{task}"
        group = groups.setdefault(name, {"task": name, "family": family(name), "project": folder, "classes": {}})
        reasons = group["classes"].setdefault(suite, [])
        if reason not in reasons:
            reasons.append(reason)

    for check in checks:
        if check["category"] != "tests":
            continue
        failures = check.get("failing_tests", [])
        if not failures:
            unresolved.append(check["name"])
        for failure in failures:
            suite = failure.split(" > ")[0].split("$")[0]
            candidates = []
            for entry in sources.get(suite, []):
                _, folder, module, default = entry
                allowed = {default}
                if folder == HAPI and default is None:
                    allowed = hapi_tasks
                elif folder == OTTER and default == "testOtter":
                    allowed.update({"testTurtle", "testContainer"})
                # A CI string can only select an existing source with a compatible local test task.
                for task in allowed:
                    if task and f":{module}:{task}" in check.get("gradle_tasks", []):
                        candidates.append((entry, task))
            if len(candidates) == 1:
                entry, task = candidates[0]
                select(entry, suite, task, "CI failure")
            else:
                unresolved.append(failure)

    for suite, entries in sources.items():
        for entry in entries:
            path, folder, _, task = entry
            if not task:
                continue
            if path in changed and (suite.endswith(("Test", "Tests", "Suite")) or folder == OTTER):
                selected = [g for g in groups.values() if suite in g["classes"] and folder == g["project"]]
                if selected:
                    for group in selected:
                        group["classes"][suite].append("changed test")
                else:
                    select(entry, suite, task, "changed test")
            elif task in {"test", "unitTest"}:
                for suffix in ("Test", "Tests"):
                    if suite.endswith(suffix):
                        basename = suite.rsplit(".", 1)[-1].removesuffix(suffix)
                        if any(
                            p.startswith(folder + "/src/main/java/") and p.endswith("/" + basename + ".java")
                            for p in changed
                        ):
                            select(entry, suite, task, "matching production source")
    # Validation consumes the networks created by the scenario. It cannot be replayed alone.
    multi = ":test-clients:hapiTestClprMultinetwork"
    validator = "com.hedera.services.bdd.suites.validation.MultiNetworkValidationTest"
    if multi in groups:
        classes = groups[multi]["classes"]
        if set(classes) == {validator}:
            unresolved.append(validator)
            del groups[multi]
        elif validator not in classes and validator in sources:
            classes[validator] = ["shared network validation"]
    ordered = sorted(groups.values(), key=lambda g: (g["family"] != "unit", g["task"]))
    return {"groups": ordered, "unresolved": sorted(set(unresolved))}


def automatic(state, checks, scope=None):
    tree = Path(state["worktree"])
    paths = claims.git(tree, "ls-files", "-z", "--", "*.java").decode().split("\0")
    return plan(tree, paths, state["scope"] if scope is None else scope, checks)
