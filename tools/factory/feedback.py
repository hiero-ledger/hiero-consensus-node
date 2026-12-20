# SPDX-License-Identifier: Apache-2.0
"""Extract small, actionable corrections. Never forward a raw build log to a repair agent."""

import json
import re
from pathlib import Path

from . import ai, github
from .triage import clean

DEFAULT_RETRIES = 1
MAX_RETRIES = 2


class Correctable(RuntimeError):
    """A local check identified a specific problem in the proposed change."""

    def __init__(self, message, feedback):
        super().__init__(message)
        self.feedback = feedback


class NoProgress(RuntimeError):
    """The proposal would reinstall a candidate already tried on this claim."""


def correction(source, findings):
    if not findings or ai.SECRET.search(json.dumps(findings, ensure_ascii=False)):
        return None
    return {"source": source, "findings": findings[:5]}


def agent(answer, locations):
    if answer["decision"] != "changes_requested":
        return None
    findings = answer["findings"]
    if not findings or any(f.get("path") not in locations or not f.get("reason", "").strip() for f in findings):
        return None
    source = "preflight" if answer["stage"] == "pre-build" else "review"
    return correction(source, [dict(path=f["path"], reason=clean(f["reason"], 500)) for f in findings])


def whitespace(output, files):
    findings = []
    for name in files:
        for line in output.decode(errors="replace").splitlines():
            match = re.fullmatch(
                re.escape(name)
                + r":(\d+): (trailing whitespace|space before tab in indent|new blank line at EOF)\.?",
                line,
            )
            if match:
                findings.append(dict(path=name, line=int(match[1]), error=match[2]))
    return correction("diff_check", findings)


def build(tree, files, log):
    # Only a compiler diagnostic or a named Spotless violation in a patched file
    # justifies another edit. A nonzero exit alone could mean a broken runner.
    errors = ai.compiler_errors(tree, files, log)
    if errors:
        return correction("compile", errors)
    with log.open("rb") as stream:
        hints = github.parse_hints(stream)
    if not any(re.search(r":spotless\w+Check$", t) for t in hints.get("gradle_tasks", [])):
        return None
    findings = []
    for relative in hints.get("format_files", []):
        matches = [name for name in files if name == relative or name.endswith("/" + relative)]
        if len(matches) == 1:
            findings.append(dict(path=matches[0], error="Spotless formatting violation"))
    return correction("spotless", findings)


def focused(tree, files, result):
    if result["exit_code"] in {124, 130, 137, 143} or result.get("invalid_report"):
        return None
    if result["status"] == "build_error":
        return build(tree, files, Path(result["log"]))
    if result["status"] != "failed" or not result["failed"] or result["missing"]:
        return None
    diagnostics = result["diagnostics"]
    if any(
        d.get("symptom") in {"container unavailable", "network startup", "timeout", "node readiness timeout"}
        for d in diagnostics
    ):
        return None
    return correction("focused_tests", [dict(d, task=result["task"]) for d in diagnostics])
