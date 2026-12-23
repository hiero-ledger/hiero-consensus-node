# SPDX-License-Identifier: Apache-2.0
"""Construct bounded agent inputs from pinned Git blobs. Never execute agent output."""

import difflib
import hashlib
import json
import re
from pathlib import Path

from . import agents, claims, reviewer

JAVA = re.compile(r"(?:platform-sdk|hedera-node|hapi)/[\w-]+/src/\w+/java/(?:\w+/)*\w+\.java")
DOC = re.compile(r"(?:[\w-]+/)*[\w-]+\.md")
SECRET = re.compile(r"(?i)(?:token|password|secret|api[_-]?key)\s*[=:]|-----BEGIN .*PRIVATE KEY-----")


def compiler_errors(tree, files, log):
    lines = log.read_text(errors="replace").splitlines()
    errors = []
    for index, line in enumerate(lines):
        match = re.fullmatch(r"(.+\.java):(\d+): error: (.+)", line)
        if not match:
            continue
        file = tree / match[1]
        if not file.is_relative_to(tree):
            continue
        name = str(file.relative_to(tree))
        if name in files and JAVA.fullmatch(name):
            detail = [
                s.strip()[:250]
                for s in lines[index + 1 : index + 5]
                if s.lstrip().startswith(("symbol:", "location:", "required:", "found:"))
            ]
            errors.append(dict(path=name, line=int(match[2]), error=match[3][:300], details=detail))
    return errors


def targets(state, tree, log, formatted):
    """Return only locations supported by the live request or local reproduction."""
    kind = state["kind"]
    locations = {}
    evidence = []
    if kind == "review":
        for item in state["threads"]:
            name, line = item["path"], item["line"]
            if line and name in state["scope"] and (JAVA.fullmatch(name) or DOC.fullmatch(name)):
                locations.setdefault(name, []).append(line)
                evidence.append(dict(path=name, line=line, request=item["excerpt"]))
    elif kind == "formatting":
        for name, data in formatted.items():
            if JAVA.fullmatch(name) or name.endswith(".properties"):
                original = (tree / name).read_bytes().splitlines()
                for tag, start, stop, _, _ in difflib.SequenceMatcher(
                    None, original, data.splitlines(), autojunk=False
                ).get_opcodes():
                    if tag != "equal":
                        locations.setdefault(name, []).append(start + 1)
                        evidence.append(
                            dict(path=name, first=start + 1, last=max(stop, start + 1), task="Spotless")
                        )
    elif kind == "compile":
        evidence = compiler_errors(tree, state["scope"], log)
        for error in evidence:
            locations.setdefault(error["path"], [1]).append(error["line"])
    elif kind == "tests":
        report = baseline(state)
        evidence = [d for r in report["results"] for d in r["diagnostics"]]
        for name in state["scope"]:
            if JAVA.fullmatch(name) and "/src/main/java/" in name:
                diff = claims.git(
                    tree,
                    "diff",
                    "--no-ext-diff",
                    "--no-textconv",
                    "-U0",
                    state["base_sha"] + "..." + state["head_sha"],
                    "--",
                    name,
                )
                lines = re.findall(rb"(?m)^@@ -[\d,]+ \+(\d+)", diff)
                if lines:
                    locations[name] = [int(n) for n in lines]
    if not locations or len(locations) > 6:
        raise RuntimeError("No narrow, supported agent repair target")
    return locations, evidence


def baseline(state):
    if not state.get("test_report") or not state.get("baseline_sha256"):
        raise RuntimeError("Rerun focused tests to record baseline evidence")
    path = Path(state["test_report"])
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != state.get("baseline_sha256"):
        raise RuntimeError("Test evidence changed")
    report = json.loads(data)
    ci = {failure.split(" > ")[0].split("$")[0] for c in report["ci"] for failure in c.get("failing_tests", [])}
    local = {d["class"].split("$")[0] for r in report["results"] for d in r["diagnostics"]}
    if (
        report["status"] != "failed"
        or report["head_sha"] != state["head_sha"]
        or ("jobs" in state and sorted(c["url"] or c["name"] for c in report["ci"]) != state["jobs"])
        or report["unresolved"]
        or not local.intersection(ci)
        or any(r["status"] not in {"passed", "failed"} for r in report["results"])
    ):
        raise RuntimeError("No matching, locally reproduced CI test failure")
    return report


def context(state, tree, locations):
    sources, windows = {}, {}
    for name, centers in locations.items():
        path = tree / name
        if (
            name not in state["scope"]
            or not path.is_relative_to(tree)
            or path.resolve() != path
            or not path.is_file()
            or path.stat().st_size > 1_000_000
        ):
            raise RuntimeError("Unsafe or oversized source")
        data = claims.git(tree, "show", f"{state['head_sha']}:{name}")
        if b"\0" in data or b"\r" in data or not data.endswith(b"\n"):
            raise RuntimeError("Expected an LF-terminated text file")
        lines = data.decode().split("\n")[:-1]
        sources[name] = lines
        radius = 55 if JAVA.fullmatch(name) else 8
        windows[name] = {
            i: lines[i - 1]
            for center in centers
            for i in range(max(1, center - radius), min(len(lines), center + radius) + 1)
            if not SECRET.search(lines[i - 1])
        }
    return sources, windows


def render(windows):
    return {name: "\n".join(f"{i}|{rows[i]}" for i in sorted(rows)) for name, rows in windows.items()}


def replacements(state, response, sources, windows, formatted):
    result = {}
    spans = {}
    budget = 100
    for edit in response["edits"]:
        name, first, last = edit["path"], edit["start_line"], edit["end_line"]
        text = edit["replacement"]
        new = text.split("\n") if text else []
        budget -= last - first + 1 + len(new)
        if (
            name not in windows
            or not 1 <= first <= last <= len(sources[name])
            or budget < 0
            or any(i not in windows[name] for i in range(first, last + 1))
            or "\r" in text
            or SECRET.search(text)
            or len(text.encode()) > 8000
        ):
            raise RuntimeError("Agent edit outside allowed source windows or budget")
        spans.setdefault(name, []).append((first, last, new))
    for name, entries in spans.items():
        lines = sources[name].copy()
        limit = len(lines) + 1
        for first, last, new in sorted(entries, reverse=True):
            if last >= limit:
                raise RuntimeError("Overlapping agent edits")
            lines[first - 1 : last] = new
            limit = first
        before = ("\n".join(sources[name]) + "\n").encode()
        after = ("\n".join(lines) + "\n").encode()
        if not lines or before == after:
            raise RuntimeError("Empty or ineffective agent patch")
        if state["kind"] == "formatting":
            if formatted.get(name) != after:
                raise RuntimeError("Agent patch differs from the local formatter")
        elif reason := reviewer.semantic_change(name, before, after, state["kind"]):
            raise RuntimeError(reason)
        result[name] = after
    if not result or len(result) > 3 or (state["kind"] == "formatting" and result != formatted):
        raise RuntimeError("Incomplete or oversized agent proposal")
    return result


def fresh_session(state, role, payload):
    answer = agents.ask(role, payload)
    sessions = state.setdefault("agent_sessions", [])
    session = answer["thread_id"]
    if session in sessions or session in {state.get("repair_thread"), state.get("preflight_thread")}:
        raise RuntimeError("Each repair and review must use a fresh session")
    sessions.append(session)
    return answer


def propose(state, tree, artifacts, log, formatted, *, retry=None):
    if retry:
        locations, evidence = state["locations"], state["evidence"]
    else:
        locations, evidence = targets(state, tree, log, formatted)
    if SECRET.search(json.dumps(evidence)):
        raise RuntimeError("Potentially sensitive evidence requires manual review")
    sources, windows = context(state, tree, locations)
    payload = dict(
        number=state["number"],
        head_sha=state["head_sha"],
        kind=state["kind"],
        evidence=evidence,
        source=render(windows),
    )
    if retry:
        if SECRET.search(json.dumps(retry, ensure_ascii=False)) or len(retry["patch"].encode()) > 48_000:
            raise RuntimeError("Retry context is sensitive or too large")
        payload["retry"] = retry
    response = fresh_session(state, "repair", payload)
    path = artifacts / f"proposal-{state['attempts']}.json"
    claims.save_json(path, dict(response, head_sha=state["head_sha"], number=state["number"]))
    state.update(proposal=str(path), repair_thread=response["thread_id"])
    if response["decision"] == "abstain":
        state["status"] = "abstained"
        raise agents.Abstained(response["summary"])
    edits = replacements(state, response, sources, windows, formatted)
    state.update(locations=locations, evidence=evidence)
    return edits


def token_changes(patch):
    """Highlight small identifier and operator substitutions in visually similar lines."""

    def tokens(sign):
        return re.findall(
            r"[\w$]+|[^\s]",
            "\n".join(
                line[1:]
                for line in patch.splitlines()
                if line.startswith(sign) and not line.startswith(sign * 3 + " ")
            ),
        )

    old, new = tokens("-"), tokens("+")
    return [
        dict(removed=old[a:b], added=new[c:d])
        for op, a, b, c, d in difflib.SequenceMatcher(None, old, new).get_opcodes()
        if op != "equal"
    ][:50]


def critique(state, patch, stage, checks):
    tree = Path(state["worktree"])
    locations = state.get("locations")
    if not locations:
        locations = {}
        for name in state["files"]:
            hunk = claims.git(tree, "diff", "--no-ext-diff", "--no-textconv", "-U0", "HEAD", "--", name)
            locations[name] = [int(n) for n in re.findall(rb"(?m)^@@ -(\d+)", hunk)]
    _, windows = context(state, tree, locations)
    if SECRET.search(patch.decode()) or len(patch) > 48_000:
        raise RuntimeError("Patch is sensitive or too large for agent review")
    payload = dict(
        number=state["number"],
        head_sha=state["head_sha"],
        kind=state["kind"],
        stage=stage,
        source_only=state.get("source_only", False),
        source=render(windows),
        evidence=state.get("evidence", []),
        patch=patch.decode(),
        token_changes=token_changes(patch.decode()),
        verification=checks,
    )
    answer = fresh_session(state, "review", payload)
    if any(f["path"] not in locations or not f["reason"].strip() for f in answer["findings"]):
        raise RuntimeError("Invalid review finding")
    if answer["decision"] != "approve" and not answer["findings"]:
        answer["findings"].append({"reason": answer["summary"]})
    answer.update(head_sha=state["head_sha"], patch_sha256=hashlib.sha256(patch).hexdigest(), stage=stage)
    return answer
