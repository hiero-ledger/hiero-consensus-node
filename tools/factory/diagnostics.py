# SPDX-License-Identifier: Apache-2.0
"""Bounded, structured evidence from Gradle logs and fresh JUnit reports."""

import re
import xml.etree.ElementTree as ET


def family(task):
    if task.startswith(":test-clients:") and not task.endswith(":unitTest"):
        return "hapi"
    if task.startswith(":consensus-otter-tests:") and not task.endswith(":test"):
        return "otter"
    return "integration" if task.endswith(":testIntegration") else "unit"


# Describe recognizable symptoms, without printing free-form exceptions or network logs.
SYMPTOMS = (
    ("signed state write failed", r"unable to write signed state to disk"),
    (
        "container unavailable",
        r"valid Docker environment|Cannot connect to the Docker daemon|ContainerLaunchException",
    ),
    ("node readiness timeout", r"did not reach status|waiting for .* to become active"),
    ("stopped node submitted a bundle", r"The stopped node cannot have submitted"),
    ("invocation count mismatch", r"Too(Few|Many)ActualInvocations|Wanted but not invoked"),
    ("state disagreement", r"inconsistent state signature|\bISS\b|state hash mismatch"),
    ("round divergence", r"divergent rounds|inconsistent rounds|inconsistent consensus|consensus mismatch"),
    ("unexpected node log", r"Expected no message with level higher than"),
    ("reconnect", r"reconnect"),
    ("network startup", r"BindException|Address already in use|failed to start network"),
    ("timeout", r"TimeoutException|timed out|timeout exceeded"),
    ("assertion", r"Assertion(Failed)?Error|expected:"),
)


def detail(suite, lines, case=""):
    """Keep the first test failure separate from subsequent log/stream validation failures."""
    text = "\n".join(lines)[:8192]
    result = {"class": suite}
    if match := re.search(r"([\w-]{1,80}) (logs|streams)\b", case):
        result.update(network=match[1], validation=match[2])
    elif match := re.fullmatch(r"([a-zA-Z_]\w{0,125})(?:\(\))?(?: \([0-9.ms h]+\))?", case):
        result["method"] = match[1]
    if match := re.search(r"\b([\w.]+(?:Exception|Error|ActualInvocations))\b", text):
        result["exception"] = match[1][:150]
    if match := re.search(r"\b([\w$]+\.java:\d+)\)", text):
        frames = re.findall(r"\b([\w$]+\.java:\d+)\)", text)
        result["location"] = next((f for f in frames if f.startswith(suite.rsplit(".", 1)[-1] + ".")), match[1])
    for key, pattern in (
        ("node", r"(?:Node '|/)(node-?\d+)(?:'|/)"),
        ("round", r"\bround (\d+)\b"),
        ("seed", r"Random seed: (-?\d{1,20})L?"),
        ("timeout", r"within (PT[0-9.HMS]+)"),
        ("observed_status", r"StatusLookupAttempt\[source=\w+, status=(\w+)"),
        ("grpc", r"grpcStatus=(UP|DOWN)"),
        ("expected_calls", r"Wanted (\d+) times?"),
        ("actual_calls", r"But was (\d+) times?"),
        ("environment", r"(?i)\b(turtle|falcon|container)\b"),
    ):
        if match := re.search(pattern, text):
            result[key] = match[1]
    for label, pattern in SYMPTOMS:
        if re.search(pattern, text, re.I):
            result["symptom"] = label
            break
    return result


def junit(directory, started, selectors):
    """Count only newly generated cases. A successful build with no matching cases is inconclusive."""
    counts = {"executed": 0, "skipped": 0, "failed": 0, "diagnostics": []}
    matched = set()
    for path in directory.glob("TEST-*.xml"):
        if path.is_symlink() or path.stat().st_mtime_ns < started:
            continue
        with path.open("rb") as report:
            data = report.read(16 * 1024 * 1024 + 1)
        if len(data) > 16 * 1024 * 1024 or b"<!DOCTYPE" in data or b"<!ENTITY" in data or b"\x00" in data:
            counts["invalid_report"] = True
            continue
        try:
            root = ET.fromstring(data.decode("utf-8"))
        except (ET.ParseError, ValueError):
            counts["invalid_report"] = True
            continue
        for case in root.iter("testcase"):
            suite = case.get("classname", "")
            if case.find("skipped") is not None:
                counts["skipped"] += 1
                continue
            counts["executed"] += 1
            matched.add(suite.split("$")[0])
            errors = case.findall("failure") + case.findall("error")
            if errors:
                counts["failed"] += 1
                if len(counts["diagnostics"]) < 10:
                    error = errors[0]
                    lines = [error.get("type", ""), error.get("message", ""), error.text or ""]
                    counts["diagnostics"].append(detail(suite[:250], lines, case.get("name", "")))
    counts["missing"] = sorted(set(selectors) - matched)
    return counts


def recurring(checks):
    """Compare symptoms across distinct CI runs. Different seeds and rounds can expose the same failure."""
    seen = {}
    for check in checks:
        url = check.get("url") or ""
        if not url:
            continue
        for item in check.get("diagnostics", []):
            if not item.get("symptom"):
                continue
            key = (item["class"], item.get("method"), item.get("validation"), item["symptom"])
            seen.setdefault(key, set()).add(url)
    return [
        {"class": suite, "method": method, "validation": validation, "symptom": symptom, "jobs": sorted(jobs)}
        for (suite, method, validation, symptom), jobs in seen.items()
        if len(jobs) > 1
    ]
