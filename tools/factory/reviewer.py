# SPDX-License-Identifier: Apache-2.0
"""Read-only reviewer. Runs under python -I without loading the repairer or the PR's modules."""

import difflib
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path


def git(tree, *args):
    result = subprocess.run(
        ["git", "--no-optional-locks", "-c", "core.hooksPath=/dev/null", *args],
        cwd=tree,
        capture_output=True,
        timeout=60,
    )
    if result.returncode:
        raise RuntimeError(f"Review could not read git {args[0]}")
    return result.stdout


def properties(data):
    """Ignore empty header lines only. Every setting and continuation byte must survive."""
    lines = data.splitlines(keepends=True)
    header = []
    for index, line in enumerate(lines):
        if not line.strip():
            continue
        if not line.lstrip().startswith((b"#", b"!")):
            return header, lines[index:]
        header.append(line)
    return header, []


# Retain literals and comments verbatim. Normalize ordinary spacing but keep token boundaries,
# including between adjacent operators. Decline text blocks and Unicode preprocessing escapes.
PARTS = re.compile(rb"""//[^\r\n]*|/\*.*?\*/|"(?:[^"\\\r\n]|\\.)*"|'(?:[^'\\\r\n]|\\.)*'|[ \t\r\n]+|.""", re.S)


def java_layout(data):
    if b'"""' in data or b"\\u" in data or b"\0" in data:
        raise ValueError("Unsupported Java literal or escape")
    parts = []
    for match in PARTS.finditer(data):
        value = match[0]
        if value in (b'"', b"'"):
            raise ValueError("Unrecognized Java quoting")
        if value[:1] in b" \t\r\n":
            if parts and parts[-1] not in (b"(", b",", b"{"):
                parts.append(b" ")
        else:
            parts.append(value)
    if parts and parts[-1] == b" ":
        parts.pop()
    return parts


def review_import(tree, head, name, before, after):
    if not name.endswith(".java") or "/src/" not in name:
        return False
    lines = after.splitlines(keepends=True)
    for index, line in enumerate(lines):
        match = re.fullmatch(rb"import ((?:[a-zA-Z_]\w*\.)+([A-Z]\w*));\n", line)
        if not match or line in before:
            continue
        qualified, symbol = (group.decode() for group in match.groups())
        # The only permitted insertion is this import and an optional preceding empty line.
        start = index - 1 if index and lines[index - 1] == b"\n" else index
        if all(b"".join(lines[:i] + lines[index + 1 :]) != before for i in {start, index}):
            continue
        # An import-looking line inside a text block or comment must not count.
        prefix = b"".join(lines[:index])
        prefix = re.sub(rb"//[^\r\n]*|/\*.*?\*/", b"", prefix, flags=re.S)
        if not re.fullmatch(rb"\s*package [\w.]+;\s*(?:import (?:static )?[\w.*]+;\s*)*", prefix):
            return False
        if not re.search(rb"\b" + match[2] + rb"\b", before):
            return False
        root = name.split("/src/", 1)[0] + "/src/main/java/"
        target = root + qualified.replace(".", "/") + ".java"
        paths = git(tree, "ls-tree", "-r", "--name-only", "-z", head, "--", root).decode().split("\0")
        if [p for p in paths if p.endswith("/" + symbol + ".java")] != [target]:
            return False
        source = git(tree, "show", f"{head}:{target}")
        package = qualified.rsplit(".", 1)[0].encode()
        return bool(re.search(rb"(?m)^package " + re.escape(package) + rb";$", source))
    return False


def semantic_change(name, before, after, kind):
    """Independent bounds on semantic edits. Run before writing and again against Git."""
    if len(after) > 1_000_000 or b"\x00" in after or not after.endswith(b"\n"):
        return "Invalid agent output file"
    old, new = before.splitlines(), after.splitlines()
    changes = [
        (old[a:b], new[c:d])
        for op, a, b, c, d in difflib.SequenceMatcher(None, old, new).get_opcodes()
        if op != "equal"
    ]
    if not changes or sum(len(a) + len(b) for a, b in changes) > 100:
        return "Agent patch exceeds the review budget or changes no lines"
    added = b"\n".join(line for _, block in changes for line in block)
    if kind == "review" and name.endswith(".md"):
        protected = rb"(?m)^#+ .*|!?\[[^\n]*?\]\([^\n]*?\)|`[^`\n]*`|https?://[^\s)]+|<[^>\n]+>"
        if re.findall(protected, before) != re.findall(protected, after) or b"<!--" in added:
            return "Markdown headings, links, markup and code must remain unchanged"
        return None
    if not name.endswith(".java") or "/src/" not in name or (kind == "tests" and "/src/main/java/" not in name):
        return "Unsupported agent source type"
    if re.search(
        rb"\\u|@(?:Disabled|SuppressWarnings|Ignore|EnabledIf|DisabledIf)|assume\w*\(|"
        rb"Runtime\.|ProcessBuilder|System\.(?:exit|getenv)|java\.(?:net|io|nio)|"
        rb"Class\.forName|\.exec\(|Thread\.sleep|setAccessible\(",
        added,
    ):
        return "Potentially unsafe Java edit or suppressed check"
    if "/src/main/java/" not in name:
        protected = rb"(?m)^.*(?:@\w*Test|assert\w*\(|verify\(|\.isEqualTo\(|\b(?:void|class)\s+\w+).*$"
        if re.findall(protected, before) != re.findall(protected, after):
            return "Test declarations, assertions and verifications must remain intact"
    return None


def inspect_file(tree, head, kind, name, ai=False):
    path = tree / name
    if path.resolve() != path or not path.is_file() or path.stat().st_size > 1_000_000:
        return "Expected a regular file up to 1 MB inside the checkout"
    before = git(tree, "show", f"{head}:{name}")
    after = path.read_bytes()
    if not before or not after or before == after or b"\0" in before + after:
        return "Missing, empty, binary or unchanged input"
    if ai and kind in {"review", "compile", "tests"}:
        return semantic_change(name, before, after, kind)
    if kind == "compile":
        if review_import(tree, head, name, before, after):
            return None
        return "Expected only one referenced, unique same-module import"
    if kind == "formatting":
        if name.endswith(".properties") and properties(before) == properties(after):
            return None
        if name.endswith(".java"):
            try:
                if java_layout(before) == java_layout(after):
                    return None
            except ValueError as exc:
                return str(exc)
            return "Java tokens, comments, literals or token boundaries changed"
    return "Cannot establish a formatting-only change"


def review_tasks(tree, files):
    """Check entire affected Java modules, including files whose lines Git would otherwise hide."""
    java = [name for name in files if name.endswith(".java")]
    if not java:
        return []
    settings = git(tree, "show", "HEAD:settings.gradle.kts").decode()
    aliases = dict(re.findall(r'module\("([\w-]+)"\)\s*\{\s*artifact\s*=\s*"([\w-]+)"', settings))
    modules = {Path(name.split("/src/", 1)[0]).name for name in java}
    if not all(re.fullmatch(r"[\w-]+", module) for module in modules):
        raise ValueError("Invalid Java module")
    return sorted({f":{aliases.get(module, module)}:spotlessJavaCheck" for module in modules})


def inspect(request):
    tree = Path(request["worktree"])
    head = request["head_sha"]
    base = request["base_sha"]
    kind = request["kind"]
    semantic = request.get("ai", False) and kind in {"review", "compile", "tests"}
    findings = []
    if git(tree, "rev-parse", "HEAD").decode().strip() != head:
        raise RuntimeError("Review head changed")
    scope = set(git(tree, "diff", "--no-renames", "--name-only", "-z", f"{base}...{head}").decode().split("\0"))
    entries = git(tree, "status", "--porcelain=v1", "-z", "--no-renames", "--untracked-files=all")
    files = []
    for entry in entries.decode().split("\0")[:-1]:
        name = entry[3:]
        if not entry.startswith(" M ") or name not in scope:
            findings.append({"path": name, "reason": "Staged, untracked or outside the original PR diff"})
            continue
        files.append(name)
        reason = inspect_file(tree, head, kind, name, request.get("ai", False))
        if reason:
            findings.append({"path": name, "reason": reason})
    if git(tree, "diff", "--summary", "HEAD", "--"):
        findings.append({"reason": "File type, mode or structure changed"})
    patch = git(tree, "diff", "--no-ext-diff", "--no-textconv", "--binary", "HEAD", "--")
    digest = hashlib.sha256(patch).hexdigest()
    evidence = json.loads((Path(request["artifacts"]) / "verification.json").read_text())
    expected = ["spotlessCheck"]
    if kind == "compile":
        expected = ["assemble", ":yahcli:fatModuleJar", "spotlessCheck"]
    elif request["source_only"]:
        expected = ["spotlessJavaCheck"]
    elif semantic and kind == "review":
        expected = review_tasks(tree, files)
    tests = evidence.get("tests", [])
    if semantic and any(name.endswith(".java") for name in files):
        if not tests:
            findings.append({"reason": "Semantic Java repairs require passing focused tests"})
        preflight = Path(evidence.get("preflight", ""))
        if preflight.parent != Path(request["artifacts"]) or not preflight.is_file() or preflight.is_symlink():
            findings.append({"reason": "Missing pre-build review"})
        else:
            attestation = json.loads(preflight.read_text())
            if (
                attestation.get("decision") != "approve"
                or attestation.get("head_sha") != head
                or attestation.get("patch_sha256") != digest
                or not request.get("preflight_thread")
                or attestation.get("thread_id") != request["preflight_thread"]
            ):
                findings.append({"reason": "Pre-build approval does not match this patch"})
    if not request["source_only"] and any(name.endswith(".java") for name in files) and "tests" not in evidence:
        findings.append({"reason": "Missing Java test selection evidence"})
    if (
        not files
        or not patch
        or digest != request["patch_sha256"]
        or evidence.get("patch_sha256") != digest
        or evidence.get("head_sha") != head
        or evidence.get("number") != request["number"]
        or evidence.get("files") != sorted(files)
        or evidence.get("passed") is not True
        or evidence.get("diff_check") is not True
        or evidence.get("tasks") != expected
        or any(
            r.get("status") != "passed"
            or r.get("exit_code") != 0
            or not r.get("executed")
            or r.get("failed")
            or r.get("missing")
            for r in tests
        )
    ):
        findings.append({"reason": "Missing or inconsistent verification for this exact patch"})
    return {
        "number": request["number"],
        "head_sha": head,
        "patch_sha256": digest,
        "reviewer": "independent local rules",
        "source_only": request["source_only"],
        "verification_tasks": evidence.get("tasks", []),
        "tests_executed": sum(r.get("executed", 0) for r in tests),
        "files": sorted(files),
        "policy": "bounded semantic edit"
        if semantic
        else ("single same-module import" if kind == "compile" else "layout only"),
        "findings": findings,
        "verdict": "changes_requested" if findings else "passed",
    }


if __name__ == "__main__":
    print(json.dumps(inspect(json.load(sys.stdin))))
