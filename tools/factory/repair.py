# SPDX-License-Identifier: Apache-2.0
"""Reproduce an eligible failure, prepare a narrow patch, then verify those exact bytes."""

import hashlib
import json
import os
import re
import subprocess
import tempfile
from pathlib import Path

from . import agents, claims, feedback, github
from .claims import git

COMPILE = ["assemble", ":yahcli:fatModuleJar"]
FORMAT = ["spotlessCheck"]
SOURCE_FORMAT = ["spotlessJavaCheck"]
COMPILER_MEMORY = Path(__file__).resolve().with_name("compiler-memory.gradle")
MAX_ATTEMPTS = 2
BUILD_IMAGE = "gradle:9-jdk25@sha256:252142bf1c383d09281569bafad41e4cd4e5bb1e08f275fe3e735adb761e20e4"


def inspect_tree(state):
    tree = Path(state["worktree"])
    if (
        not (tree / ".git").is_file()
        or tree.resolve() == claims.ROOT
        or claims.common_dir(tree) != claims.common_dir(claims.ROOT)
        or git(tree, "rev-parse", "--abbrev-ref", "HEAD").strip() != b"HEAD"
        or git(tree, "rev-parse", "HEAD").decode().strip() != state["head_sha"]
    ):
        raise RuntimeError("Expected the detached claim worktree at the pinned head")
    status = git(tree, "status", "--porcelain=v1", "-z", "--no-renames", "--untracked-files=all")
    changed = []
    for entry in status.decode().split("\0")[:-1]:
        path = entry[3:]
        if not entry.startswith(" M ") or path not in state["scope"]:
            raise RuntimeError(f"Unexpected staged, untracked or out-of-scope change: {entry}")
        changed.append(path)
    return changed


def isolated_build(tree, command):
    """Keep GitHub-hosted builds outside the process namespace holding the Claude and GitHub keys."""
    cache = Path(os.environ["RUNNER_TEMP"]) / "factory-gradle"
    cache.mkdir(mode=0o700, exist_ok=True)
    # The linked tree needs read access to its Git object store and the trusted wrapper/init scripts.
    return [
        "docker",
        "run",
        "--rm",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--user",
        f"{os.getuid()}:{os.getgid()}",
        "--env",
        "HOME=/tmp",
        "--env",
        "GRADLE_USER_HOME=/factory-gradle",
        "--env",
        "GIT_OPTIONAL_LOCKS=0",
        "--mount",
        f"type=bind,src={claims.ROOT},dst={claims.ROOT},readonly",
        "--mount",
        f"type=bind,src={tree},dst={tree}",
        "--mount",
        f"type=bind,src={cache},dst=/factory-gradle",
        "--workdir",
        str(tree),
        "--entrypoint",
        "/usr/bin/env",
        BUILD_IMAGE,
        *command,
    ]


def gradle(tree, tasks, log, *, wrapper="./gradlew"):
    # No shell or task names from review text, CI logs or the queue.
    command = [
        wrapper,
        "--console=plain",
        "--no-scan",
        "--max-workers=4",
        "--init-script",
        str(COMPILER_MEMORY),
        *tasks,
    ]
    if os.getenv("GITHUB_ACTIONS") == "true":
        command = isolated_build(tree, command)
    env = {k: os.environ[k] for k in ("HOME", "PATH", "JAVA_HOME", "TMPDIR", "LANG") if k in os.environ}
    with log.open("wb") as stream:
        result = subprocess.run(
            command,
            cwd=tree,
            env=env,
            stdin=subprocess.DEVNULL,
            stdout=stream,
            stderr=subprocess.STDOUT,
            timeout=1800,
        )
    return result.returncode


def regular(tree, path):
    return path.resolve().is_relative_to(tree.resolve()) and path.resolve() == path and path.is_file()


def property_definitions(data):
    # Preserve the complete body from the first setting, including continuation lines.
    lines = data.splitlines(keepends=True)
    for i, line in enumerate(lines):
        if line.strip() and not line.lstrip().startswith((b"#", b"!")):
            return b"".join(lines[i:])
    return b""


def formatted_files(tree, scope, log):
    with log.open("rb") as stream:
        hints = github.parse_hints(stream)
    formats = [
        task.rsplit(":", 1)[-1].removesuffix("Check")
        for task in hints.get("gradle_tasks", [])
        if re.search(r":spotless\w+Check$", task)
    ]
    reported = hints.get("format_files", [])
    edits = {}
    for name in scope:
        source = tree / name
        if not regular(tree, source):
            continue
        # Spotless stores only the files needing corrections in each module's clean directory.
        for project in source.parents:
            relative = source.relative_to(project)
            if str(relative) in reported or name in reported:
                for formatter in formats:
                    clean = project / "build" / "spotless-clean" / formatter / relative
                    if not regular(tree, clean):
                        continue
                    before, after = source.read_bytes(), clean.read_bytes()
                    if not after or before == after:
                        continue
                    if source.suffix == ".properties" and property_definitions(before) != property_definitions(
                        after
                    ):
                        raise RuntimeError(f"Formatter changed property definitions in {name}")
                    edits[name] = after
            if project == tree:
                break
    return edits


def format_sources(tree, scope, log, *, proposed=None):
    """Treat Java sources as formatter inputs only, never as a build or test project."""
    with tempfile.TemporaryDirectory() as temp:
        project = Path(temp).resolve()
        (project / "settings.gradle").write_text("rootProject.name = 'factory-format'\n")
        (project / "build.gradle").write_bytes(Path(__file__).with_name("formatter.gradle").read_bytes())
        inputs = {}
        for index, name in enumerate(scope):
            source = tree / name
            if not regular(tree, source) or source.suffix != ".java":
                raise RuntimeError("Expected regular Java sources")
            relative = f"src/{index}/{source.name}"
            dest = project / relative
            dest.parent.mkdir(parents=True)
            dest.write_bytes(source.read_bytes() if proposed is None else proposed[name])
            inputs[relative] = name
        code = gradle(project, SOURCE_FORMAT, log, wrapper=str(claims.ROOT / "gradlew"))
        edits = formatted_files(project, inputs, log) if code else {}
        return code, {inputs[p]: data for p, data in edits.items()}


def missing_imports(tree, scope, log):
    """Handle javac missing classes only when a single source in the module declares that name."""
    errors = log.read_text(errors="replace")
    diagnostics = re.findall(
        r"(?m)^([^\n]+\.java):\d+: error: cannot find symbol\n(?:[^\n]*\n){0,3}?\s*symbol:\s+class (\w+)",
        errors,
    )
    edits = {}
    for file, symbol in diagnostics:
        source = tree / file
        if not regular(tree, source):
            continue
        name = str(source.relative_to(tree))
        if name not in scope or "/src/" not in name:
            continue
        module = name.split("/src/", 1)[0]
        root = tree / module / "src/main/java"
        matches = [p for p in root.rglob(f"{symbol}.java") if regular(tree, p)]
        if len(matches) != 1:
            continue
        qualified = ".".join(matches[0].relative_to(root).with_suffix("").parts)
        package = qualified.rpartition(".")[0]
        if not re.fullmatch(r"[\w.]+", package):
            continue
        text = edits.get(name, source.read_bytes()).decode()
        if f"package {package};" in text or re.search(rf"(?m)^import [\w.]+\.{symbol};", text):
            continue
        imports = list(re.finditer(r"(?m)^import ([\w.]+);$", text))
        declaration = re.search(r"(?m)^package [\w.]+;$", text)
        if not declaration:
            continue
        line = f"import {qualified};"
        if imports:
            following = next((m for m in imports if m[1] > qualified), None)
            idx = following.start() if following else imports[-1].end() + 1
            text = text[:idx] + line + "\n" + text[idx:]
        else:
            idx = declaration.end()
            text = text[:idx] + "\n\n" + line + text[idx:]
        edits[name] = text.encode()
    return edits


def diff(tree):
    return git(tree, "diff", "--no-ext-diff", "--no-textconv", "--binary", "HEAD", "--")


class NotReproduced(RuntimeError):
    """The baseline build already passed."""


def repair(state, tree, artifacts):
    use_agent = state.get("ai", False)
    allowed = {"claimed", "repair_failed", "not_reproduced"}
    if use_agent and state["kind"] == "tests":
        allowed = {"tests_failed"}
    if state["status"] not in allowed or inspect_tree(state):
        raise RuntimeError("Repair needs a clean, unrepaired claim. Existing changes were preserved.")
    if state["attempts"] >= MAX_ATTEMPTS:
        raise RuntimeError("Repair attempt limit reached")
    state["attempts"] += 1
    state["status"] = "repair_failed"
    log = artifacts / f"reproduce-{state['attempts']}.log"
    compiling = state["kind"] == "compile"
    edits = {}
    # Review threads are actionable without a build failure. Test repairs require a saved failed baseline.
    if use_agent and state["kind"] in {"tests", "review"}:
        code = None
    elif state.get("source_only"):
        code, edits = format_sources(tree, state["scope"], log)
    else:
        code = gradle(tree, COMPILE if compiling else FORMAT, log)
    if inspect_tree(state):
        raise RuntimeError("Build changed the worktree during reproduction")
    if code == 0:
        claims.check_live(state)
        state["status"] = "not_reproduced"
        raise NotReproduced(f"Failure did not reproduce. No patch prepared. See {log}")
    if not state.get("source_only") and (not use_agent or state["kind"] == "formatting"):
        strategy = missing_imports if compiling else formatted_files
        edits = strategy(tree, state["scope"], log)
    if use_agent:
        edits = agent_edits(state, tree, artifacts, log, edits)
    if not edits:
        raise RuntimeError(f"No supported in-scope fix found. Inspect {log}")
    install(state, tree, artifacts, edits)


def agent_edits(state, tree, artifacts, log, formatted, *, retry=None):
    from .ai import propose
    from .reviewer import java_layout, semantic_change

    edits = propose(state, tree, artifacts, log, formatted, retry=retry)
    java = [name for name in edits if name.endswith(".java")]
    if java and state["kind"] != "formatting":
        fmt_log = artifacts / f"format-proposal-{state['attempts']}.log"
        code, changes = format_sources(tree, java, fmt_log, proposed=edits)
        if code and not changes:
            raise RuntimeError(f"Could not format agent proposal. See {fmt_log}")
        for name, data in changes.items():
            original = git(tree, "show", f"{state['head_sha']}:{name}")
            if java_layout(edits[name]) != java_layout(data) or semantic_change(
                name, original, data, state["kind"]
            ):
                raise RuntimeError("Formatting changed the meaning or scope of the agent patch")
            edits[name] = data
        state["formatted"] = sorted(changes)
    return edits


def require_patch(state, tree, patch):
    digest = hashlib.sha256(patch).hexdigest()
    if (
        not patch
        or state.get("patch_sha256", digest) != digest
        or sorted(inspect_tree(state)) != state["files"]
        or diff(tree) != patch
        or Path(state["patch"]).read_bytes() != patch
    ):
        raise RuntimeError("Worktree no longer matches the prepared patch")


def install(state, tree, artifacts, edits, *, previous=None):
    # A retry is a complete replacement against HEAD. Only restore files from
    # the exact rejected diff, never reset the checkout or discard other work.
    restore = {}
    if previous is not None:
        restore = {
            name: git(tree, "show", f"{state['head_sha']}:{name}") for name in state["files"] if name not in edits
        }
    claims.check_live(state)
    if previous is not None:
        require_patch(state, tree, previous)
    elif inspect_tree(state):
        raise RuntimeError("Worktree changed during diagnosis")
    fingerprint = {name: hashlib.sha256(data).hexdigest() for name, data in edits.items()}
    if fingerprint in state.setdefault("candidate_hashes", []):
        raise feedback.NoProgress("Repair repeated a previously rejected patch")
    changes = restore | edits
    for name in changes:
        if not regular(tree, tree / name):
            raise RuntimeError(f"Unsafe patch target: {name}")
    for name, data in changes.items():
        (tree / name).write_bytes(data)
    state["candidate_hashes"].append(fingerprint)
    if sorted(inspect_tree(state)) != sorted(edits):
        raise RuntimeError("Resulting diff does not match planned files")
    patch = artifacts / "repair.patch"
    data = diff(tree)
    patch.write_bytes(data)
    state.pop("human_decision", None)
    state.update(
        status="repaired",
        files=sorted(edits),
        patch=str(patch),
        verifications=0,
        failed_verifications=0,
        patch_sha256=hashlib.sha256(data).hexdigest(),
    )


def verify(state, tree, artifacts):
    if state["status"] not in {"repaired", "verification_failed", "verified"}:
        raise RuntimeError("Run repair before verification")
    patch = Path(state["patch"]).read_bytes()
    digest = hashlib.sha256(patch).hexdigest()

    if state.get("failed_verifications", 0) >= MAX_ATTEMPTS:
        raise RuntimeError("Verification attempt limit reached")
    state["status"] = "verification_failed"
    state.pop("human_decision", None)
    state.pop("review", None)
    state.pop("review_verdict", None)
    state["verifications"] += 1
    tasks = COMPILE + FORMAT if state["kind"] == "compile" else FORMAT
    if state.get("source_only"):
        tasks = SOURCE_FORMAT
    elif state["kind"] == "review":
        from .reviewer import review_tasks

        tasks = review_tasks(tree, state["files"])
    log = artifacts / f"verify-{state['verifications']}.log"
    report = {
        "number": state["number"],
        "head_sha": state["head_sha"],
        "files": state["files"],
        "patch": state["patch"],
        "patch_sha256": digest,
        "tasks": tasks,
        "log": str(log),
        "passed": False,
        "diff_check": False,
    }
    try:
        require_patch(state, tree, patch)
        try:
            git(tree, "diff", "--check", "HEAD", "--")
        except claims.DiffCheckFailure as exc:
            if state.get("ai") and (info := feedback.whitespace(exc.output, state["files"])):
                raise feedback.Correctable(str(exc), info) from exc
            raise
        report["diff_check"] = True
        state["failed_verifications"] = state.get("failed_verifications", 0) + 1
        semantic_java = (
            state.get("ai")
            and state["kind"] != "formatting"
            and any(name.endswith(".java") for name in state["files"])
        )
        if semantic_java:
            from .ai import critique

            decision = critique(state, patch, "pre-build", {"diff_check": True})
            preflight = artifacts / f"preflight-{state['verifications']}.json"
            claims.save_json(preflight, decision)
            state.update(preflight=str(preflight), preflight_thread=decision["thread_id"])
            report["preflight"] = str(preflight)
            report["preflight_sha256"] = hashlib.sha256(preflight.read_bytes()).hexdigest()
            if decision["decision"] != "approve":
                message = f"Agent blocked Java execution. See {preflight}"
                if info := feedback.agent(decision, state.get("locations", {})):
                    raise feedback.Correctable(message, info)
                raise agents.Abstained(message)
            claims.check_live(state)
            require_patch(state, tree, patch)
        if state.get("source_only"):
            code, _ = format_sources(tree, state["scope"], log)
            report["scope"] = "standalone Java formatting only"
        elif tasks:
            if state["kind"] == "review":
                report["scope"] = "Java formatting in the affected modules and focused tests"
                tasks = ["--init-script", str(COMPILER_MEMORY.with_name("module-format.gradle")), *tasks]
            code = gradle(tree, tasks, log)
        else:
            from .reviewer import semantic_change

            for name in state["files"]:
                if reason := semantic_change(
                    name, git(tree, "show", f"HEAD:{name}"), (tree / name).read_bytes(), "review"
                ):
                    raise RuntimeError(reason)
            report["scope"] = "Markdown structure and git diff --check"
            log.write_text(report["scope"] + " passed\n")
            code = 0
        if code:
            message = f"Gradle verification failed. See {log}"
            if state.get("ai") and code == 1 and (info := feedback.build(tree, state["files"], log)):
                raise feedback.Correctable(message, info)
            raise RuntimeError(message)
        if not state.get("source_only") and any(name.endswith(".java") for name in state["files"]):
            from . import selection, testing

            checks = []
            if state["kind"] == "tests":
                from .ai import baseline

                checks = baseline(state)["ci"]
            plan = selection.automatic(state, checks, scope=state["scope"] if semantic_java else state["files"])
            if semantic_java and (not plan["groups"] or plan["unresolved"]):
                raise RuntimeError("Semantic Java changes require a complete focused test plan")
            report["tests"] = []
            for index, group in enumerate(plan["groups"], 1):
                require_patch(state, tree, patch)
                result = testing.run_group(tree, group, log.with_suffix(f".tests-{index}.log"))
                report["tests"].append(result)
                if result["status"] != "passed":
                    message = f"Focused tests {result['status']}. See {result['log']}"
                    if state.get("ai") and (info := feedback.focused(tree, state["files"], result)):
                        raise feedback.Correctable(message, info)
                    raise RuntimeError(message)
        claims.check_live(state)
        require_patch(state, tree, patch)
        state["failed_verifications"] = 0
        state["status"] = "verified"
        state["patch_sha256"] = digest
        report["passed"] = True
    except feedback.Correctable as exc:
        report["feedback"] = exc.feedback
        raise
    finally:
        state["verification"] = str(artifacts / "verification.json")
        claims.save_json(Path(state["verification"]), report)
        state["verification_sha256"] = hashlib.sha256(Path(state["verification"]).read_bytes()).hexdigest()


def checked_report(state, key):
    data = Path(state[key]).read_bytes()
    if hashlib.sha256(data).hexdigest() != state.get(key + "_sha256"):
        raise RuntimeError(f"Saved {key} evidence changed since the last attempt")
    report = json.loads(data)
    if any(report.get(field) != state[field] for field in ("number", "head_sha", "patch_sha256")):
        raise RuntimeError(f"Saved {key} evidence is for another patch")
    return report


def retry(state, tree, root, expected_patch):
    if (
        not state.get("ai")
        or not state.get("attempt_dir")
        or state["kind"] == "formatting"
        or state["attempts"] > feedback.MAX_RETRIES
        or state["patch_sha256"] != expected_patch
    ):
        raise RuntimeError("No eligible rejected attempt for this claim")
    if state["status"] == "verification_failed":
        key = "verification"
    elif state["status"] == "verified" and state.get("review_verdict") == "changes_requested":
        key = "review"
    else:
        raise RuntimeError("Expected a failed verification or changes request")
    report = checked_report(state, key)
    if not report.get("feedback"):
        raise RuntimeError("No matching actionable feedback")
    if key == "review":
        checked_report(state, "verification")
    patch = Path(state["patch"]).read_bytes()
    require_patch(state, tree, patch)
    if state["kind"] == "tests":
        from .ai import baseline

        baseline(state)
    history = state.get("history", []) + [
        dict(attempt=state["attempts"], patch_sha256=expected_patch, feedback=report["feedback"])
    ]
    attempt = state["attempts"] + 1
    directory = root / f"attempt-{attempt}"
    directory.mkdir(mode=0o700)
    claims.save_json(directory / "feedback.json", history)
    candidate = dict(state, attempts=attempt, history=history, attempt_dir=str(directory))
    for field in (
        "review",
        "review_sha256",
        "review_verdict",
        "verification",
        "verification_sha256",
        "preflight",
        "preflight_thread",
    ):
        candidate.pop(field, None)
    edits = agent_edits(candidate, tree, directory, None, {}, retry=dict(history=history, patch=patch.decode()))
    checked_report(state, key)
    if key == "review":
        checked_report(state, "verification")
    install(candidate, tree, directory, edits, previous=patch)
    state.clear()
    state.update(candidate)


def execute(command, number, owner, expected_run=None, *, ai=False, expected_patch=None, simulation=False):
    with claims.owned(number, owner, expected_run, simulation=simulation) as state:
        if ai and command == "repair" and not state.get("ai"):
            if state["status"] not in {"claimed", "tests_failed", "repair_failed", "not_reproduced"}:
                raise RuntimeError("Existing work cannot be converted into an agent repair")
            order = claims.check_live(state)
            claims.automation_kind(order, ai=True)
            state.update(ai=True, jobs=claims.jobs(order, state["kind"]))
        if state["kind"] == "tests" and not state.get("ai"):
            raise RuntimeError(f"Test investigations do not edit code. Use ./factory test {number}")
        claims.check_live(state)
        tree, artifacts = Path(state["worktree"]), Path(state["artifacts"])
        if command == "retry":
            if not expected_run:
                raise RuntimeError("Retries require an active batch")
            retry(state, tree, artifacts, expected_patch)
        else:
            if command == "repair" and expected_run and state.get("ai"):
                directory = artifacts / "attempt-1"
                directory.mkdir(mode=0o700)
                state["attempt_dir"] = str(directory)
            operation = {"repair": repair, "verify": verify}[command]
            operation(state, tree, Path(state.get("attempt_dir", artifacts)))
        return state
