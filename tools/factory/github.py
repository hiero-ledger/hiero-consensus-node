# SPDX-License-Identifier: Apache-2.0
"""GitHub queries and shared gh transport. Only the interactive merge gate submits a mutation."""

import json
import os
import re
import subprocess
import tempfile

from .diagnostics import detail

REPO = "hiero-ledger/hiero-consensus-node"
GH = ["gh", "api", "--hostname", "github.com"]
PAGE = "pageInfo { hasNextPage endCursor }"

THREADS = (
    """
    nodes {
        isResolved isOutdated path line
        comments(first: 1) { nodes { url author { login } bodyText } }
    }
"""
    + PAGE
)
CONTEXTS = (
    """
    nodes {
        ... on CheckRun {
            id name databaseId status conclusion detailsUrl
            checkSuite { app { slug } workflowRun { databaseId workflow { databaseId name } } }
        }
        ... on StatusContext { id context state targetUrl createdAt }
    }
"""
    + PAGE
)
REVIEWS = "nodes { id state submittedAt author { __typename login } commit { oid } } " + PAGE
POLICY = "nameWithOwner viewerPermission squashMergeAllowed"
PR_FIELDS = """
    id number title url state updatedAt author { login }
    isDraft isCrossRepository headRefOid headRefName headRepository { nameWithOwner defaultBranchRef { name } }
    baseRefName baseRefOid mergeable reviewDecision
    headRef { target { oid } } baseRef { target { oid } }
    mergeStateStatus isInMergeQueue autoMergeRequest { enabledAt }
    latestOpinionatedReviews(first: 50) { %s }
    reviewThreads(first: 30) { %s }
    commits(last: 1) { nodes { commit {
        oid statusCheckRollup { id state contexts(first: 100) { %s } }
    } } }
""" % (REVIEWS, THREADS, CONTEXTS)
LIST = """
    query($size: Int!, $after: String) {
        viewer { login }
        repository(owner: "hiero-ledger", name: "hiero-consensus-node") {
            %s
            pullRequests(states: OPEN, first: $size, after: $after,
                         orderBy: {field: UPDATED_AT, direction: DESC}) {
                nodes { %s }
                %s
            }
        }
    }
""" % (POLICY, PR_FIELDS, PAGE)
SINGLE = """
    query($number: Int!) {
        viewer { login }
        repository(owner: "hiero-ledger", name: "hiero-consensus-node") {
            %s
            pullRequest(number: $number) { %s }
        }
    }
""" % (POLICY, PR_FIELDS)
STEPS = """
    query($ids: [ID!]!) {
        nodes(ids: $ids) { ... on CheckRun { id steps(first: 100) { nodes { name conclusion } } } }
    }
"""


def gh(command, **options):
    env = {k: v for k, v in os.environ.items() if k != "ANTHROPIC_API_KEY"}
    return subprocess.run(GH + command, env=env, **options)


def graphql(query, **variables):
    response = gh(
        ["graphql", "--input", "-"],
        input=json.dumps({"query": query, "variables": variables}),
        capture_output=True,
        text=True,
        timeout=90,
    )
    if response.returncode:
        raise RuntimeError(response.stderr.strip() or "gh api graphql failed")
    result = json.loads(response.stdout)
    if result.get("errors"):
        raise RuntimeError(result["errors"][0]["message"])
    return result["data"]


def connection(parent, type_name, field, fields):
    page = parent[field]
    while True:
        yield from page["nodes"]
        if not page["pageInfo"]["hasNextPage"]:
            return
        query = """
            query($id: ID!, $after: String!) {
                node(id: $id) { ... on %s { %s(first: 100, after: $after) { %s } } }
            }
        """ % (type_name, field, fields)
        more = graphql(query, id=parent["id"], after=page["pageInfo"]["endCursor"])["node"]
        if not more:
            raise RuntimeError("GitHub data changed while paging, retry the scan")
        page = more[field]


def latest_checks(contexts):
    # The same head can accumulate dozens of old assignee/title checks.
    # Keep separate jobs of the same name when different workflows produced them.
    latest = {}
    for check in contexts:
        if "context" in check:
            key = ("status", check["context"])
            order = check["createdAt"]
        else:
            suite = check["checkSuite"] or {}
            run = suite.get("workflowRun") or {}
            workflow = run.get("workflow") or {}
            key = ("check", (suite.get("app") or {}).get("slug"), workflow.get("databaseId"), check["name"])
            order = (run.get("databaseId") or 0, check["databaseId"] or 0)
        if key not in latest or order > latest[key][0]:
            latest[key] = (order, check)
    return [check for _, check in latest.values()]


def collect(pr, data=None):
    commits = pr["commits"]["nodes"]
    if not commits or commits[0]["commit"]["oid"] != pr["headRefOid"]:
        raise RuntimeError(f"PR #{pr['number']} has no matching head commit, retry the scan")
    if data:
        pr["repository"] = {key: data["repository"].get(key) for key in POLICY.split()}
        pr["viewer"] = (data.get("viewer") or {}).get("login")
    if pr.get("latestOpinionatedReviews"):
        pr["reviews"] = list(connection(pr, "PullRequest", "latestOpinionatedReviews", REVIEWS))
    rollup = commits[0]["commit"]["statusCheckRollup"]
    pr["rollup_state"] = (rollup or {}).get("state")
    pr["checks"] = latest_checks(connection(rollup, "StatusCheckRollup", "contexts", CONTEXTS)) if rollup else []
    unresolved = [t for t in connection(pr, "PullRequest", "reviewThreads", THREADS) if not t["isResolved"]]
    # Triage only edits current lines. An unresolved discussion still matters at merge time.
    pr["unresolved_threads"] = len(unresolved)
    pr["threads"] = [t for t in unresolved if not t["isOutdated"]]
    return pr


FAILURES = {"FAILURE", "ERROR", "TIMED_OUT", "ACTION_REQUIRED", "STARTUP_FAILURE"}


def add_failed_steps(prs):
    # Fetch steps only for failed jobs, without expanding every job on every PR.
    checks = [c for pr in prs for c in pr["checks"] if c.get("conclusion") in FAILURES]
    ids = list(dict.fromkeys(c["id"] for c in checks))
    steps = {}
    for start in range(0, len(ids), 40):
        for job in graphql(STEPS, ids=ids[start : start + 40])["nodes"]:
            if job:
                steps[job["id"]] = [
                    step["name"] for step in job["steps"]["nodes"] if step["conclusion"] in FAILURES
                ]
    for check in checks:
        check["failed_steps"] = steps.get(check["id"], [])


def open_prs(limit=None, include_drafts=False):
    prs, seen, cursor = [], set(), None
    while limit is None or len(prs) < limit:
        # Large batches of PRs with many checks and reviews can time out at GitHub.
        size = 10 if limit is None else min(10, limit - len(prs))
        data = graphql(LIST, size=size, after=cursor)
        page = data["repository"]["pullRequests"]
        for pr in page["nodes"]:
            if pr["number"] in seen or (pr["isDraft"] and not include_drafts):
                continue
            seen.add(pr["number"])
            prs.append(collect(pr, data))
        if not page["pageInfo"]["hasNextPage"]:
            break
        cursor = page["pageInfo"]["endCursor"]
    add_failed_steps(prs)
    return prs


class NotOpen(RuntimeError):
    """The PR is no longer open, for example after a queue snapshot was taken."""


def single_pr(number):
    data = graphql(SINGLE, number=number)
    pr = data["repository"]["pullRequest"]
    if not pr or pr["state"] != "OPEN":
        raise NotOpen(f"#{number} is not an open pull request in {REPO}")
    collect(pr, data)
    add_failed_steps([pr])
    return pr


def job_evidence(job_id):
    """Read one historical Actions job, including jobs on superseded PR heads."""
    endpoint = f"repos/{REPO}/actions/jobs/{int(job_id)}"
    result = gh([endpoint], capture_output=True, text=True, timeout=45)
    if result.returncode:
        raise RuntimeError(result.stderr.strip() or f"Cannot read job {job_id}")
    job = json.loads(result.stdout)
    return {
        "job_id": job_id,
        "head_sha": job["head_sha"],
        "url": job["html_url"],
        "conclusion": job["conclusion"],
        **log_hints(job["html_url"]),
    }


def log_hints(url):
    """Parse only diagnostic identifiers from an Actions job log. Never return raw log lines."""
    job = re.fullmatch(rf"https://github.com/{REPO}/actions/runs/\d+/job/(\d+)", url or "")
    if not job:
        return {}
    endpoint = f"repos/{REPO}/actions/jobs/{job[1]}/logs"
    with tempfile.TemporaryFile() as log:
        # gh may reject ANSI in Gradle output. Redirect exclusively to a temporary file.
        response = gh(["--allow-escape-sequences", endpoint], stdout=log, stderr=subprocess.PIPE, timeout=45)
        if response.returncode and b"unknown flag" in response.stderr:
            response = gh([endpoint], stdout=log, stderr=subprocess.PIPE, timeout=45)
        if response.returncode:
            return {"logs": "unavailable"}
        log.seek(0)
        return parse_hints(iter(lambda: log.readline(16384), b""))


def parse_hints(lines):
    """Recognize Gradle and Hiero test-logger output even in long, colorized MATS jobs."""
    hints = {}

    def record(key, value):
        values = hints.setdefault(key, [])
        if value not in values and len(values) < 10:
            values.append(value[:250])

    evidence = []
    current = None
    previous = ""
    formatting = False
    for raw in lines:
        text = raw.decode("utf-8", "replace")
        text = re.sub(r"\x1b\[[0-9;]*[Km]", "", text)
        line = re.sub(r"^\d{4}-\d\d-\d\dT[\d:.]+Z ", "", text).strip()
        if match := re.search(r"Execution failed for task '(:[\w.:-]+)'", line):
            record("gradle_tasks", match[1])
        if "files had format violations" in line:
            formatting = True
        if formatting and line.startswith("@@ -") and re.fullmatch(r"[\w./-]+", previous):
            record("format_files", previous)
        if " ✘ " in line or (" > " in line and line.endswith(" FAILED")):
            current = None
        if " ✘ " in line:
            label, _, case = line.partition(" ✘ ")
            suite = label.split(" > ")[0]
            method = re.search(r" > ([\w$]+\(\))", label) or re.match(r"([\w$]+\(\))", case)
            if re.fullmatch(r"[\w.$]+", suite):
                if len(evidence) < 10:
                    current = []
                    evidence.append((suite, current, case))
                record("failing_tests", suite + (f" > {method[1]}" if method else ""))
        elif line.endswith(" FAILED") and re.fullmatch(r"[\w.$]+(?: > [\w.$()\[\] -]+)+ FAILED", line):
            record("failing_tests", line.removesuffix(" FAILED"))
            if len(evidence) < 10:
                current = []
                evidence.append((line.split(" > ", 1)[0], current, ""))
        elif current is not None and len(current) < 14:
            current.append(line[:450])
        previous = line
    findings = [detail(*item) for item in evidence]
    if any(len(f) > 1 for f in findings):
        hints["diagnostics"] = findings
    return hints
