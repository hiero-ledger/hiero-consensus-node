# SPDX-License-Identifier: Apache-2.0
"""Local, expiring leases shared by the linked worktrees of one clone."""

import hashlib
import json
import os
import re
import subprocess
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
from uuid import uuid4

from . import github
from .triage import work_order

ROOT = Path(__file__).resolve().parents[2]
TREES = Path.home() / ".pr-factory" / "worktrees"
OUTPUT = ROOT / "build" / "factory"
SUPPORTED = ("compile", "formatting", "tests")


class Unavailable(RuntimeError):
    """An ineligible or busy PR. A queue worker can try the next candidate."""


class DiffCheckFailure(RuntimeError):
    def __init__(self, output):
        super().__init__("git diff --check reported whitespace errors")
        self.output = output


def git_env():
    return {k: v for k, v in os.environ.items() if not k.startswith("GIT_") and k != "ANTHROPIC_API_KEY"} | {
        "GIT_TERMINAL_PROMPT": "0"
    }


def git(cwd, *args):
    result = subprocess.run(
        ["git", "-c", "core.hooksPath=/dev/null", *args],
        cwd=cwd,
        capture_output=True,
        timeout=180,
        env=git_env(),
    )
    if result.returncode == 2 and args[:2] == ("diff", "--check"):
        raise DiffCheckFailure(result.stdout)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors="replace").strip() or f"git {args[0]} failed")
    return result.stdout


def common_dir(cwd):
    return Path(os.fsdecode(git(cwd, "rev-parse", "--path-format=absolute", "--git-common-dir")).strip())


def check_tree(path, head):
    """Inspect a linked checkout without running its factory, hooks or build."""
    tree = path.resolve(strict=True)
    if (
        not (tree / ".git").is_file()
        or common_dir(tree).resolve() != common_dir(ROOT).resolve()
        or git(tree, "rev-parse", "--abbrev-ref", "HEAD").strip() != b"HEAD"
        or git(tree, "rev-parse", "HEAD").decode().strip() != head
        or git(tree, "--no-optional-locks", "-c", "core.fsmonitor=false", "status", "--porcelain", "-uall")
    ):
        raise Unavailable("Expected a clean, detached worktree of this clone at the current PR head")
    return str(tree)


def save_json(path, value):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(value, indent=2) + "\n", encoding="utf-8")
    temp.replace(path)


def read_record(ref, name):
    path = Path(ref["path"])
    data = path.read_bytes()
    if path.is_symlink() or hashlib.sha256(data).hexdigest() != ref["sha256"]:
        raise RuntimeError(f"{name} record has changed")
    return json.loads(data)


def now():
    return datetime.now(timezone.utc)


def claim_directory(number):
    return common_dir(ROOT) / "factory" / str(number)


def confirmed_publication(number, owner, head, target, *, expected=None):
    """Recovery and merging may outlive the lease, but must stay on the confirmed publication."""
    path = claim_directory(number) / "publication.json"
    if not path.is_file():
        raise Unavailable("No confirmed publication for this PR")
    ref = json.loads(path.read_text())
    if expected is not None and ref != expected:
        raise Unavailable("Publication changed during recovery")
    if not isinstance(ref, dict) or not isinstance(ref.get("path"), str) or not ref.get("sha256"):
        raise Unavailable("Malformed publication reference")
    receipt = read_record(ref, "Publication")
    if not isinstance(receipt, dict) or not isinstance(receipt.get("packet"), dict):
        raise Unavailable("Malformed publication receipt")
    packet = receipt["packet"]
    if (
        receipt.get("published") is not True
        or receipt.get("dry_run") is not False
        or receipt.get("status") != "published"
        or receipt.get("number") != number
        or receipt.get("commit_sha") != head
        or not isinstance(packet.get("commit"), dict)
        or packet["commit"].get("sha") != head
        or packet.get("target") != target
        or packet.get("number") != number
        or packet.get("owner") != owner
        or packet.get("repository") != github.REPO
        or packet.get("delivery") != "pr_branch"
        or (
            "recovery" in packet
            and (not isinstance(packet["recovery"], dict) or packet["recovery"].get("dry_run") is not False)
        )
    ):
        raise Unavailable("A confirmed publication for this PR, commit, destination and owner is required")
    return ref


@contextmanager
def locked(number, *, simulation=False):
    try:
        import fcntl
    except ImportError:
        raise RuntimeError("Local repair commands require POSIX file locking") from None

    directory = claim_directory(number)
    directory.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = directory / ("simulation.json" if simulation else "claim.json")
    with (directory / "lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Unavailable(f"#{number} is busy") from None
        original = path.read_text() if path.exists() else "{}"
        state = json.loads(original)
        try:
            yield state
        finally:
            if state and state != json.loads(original):
                save_json(path, state)


def review_target(order):
    return {a["kind"] for a in order["actions"]} == {"review"} and any(
        t["line"] and t["url"] and t["path"].endswith((".java", ".md")) for t in order.get("review_threads", [])
    )


def current(number, *, source_only=False, ai=False):
    raw = github.single_pr(number)
    order = work_order(raw)
    if order["fork"] is not source_only or order["draft"]:
        raise Unavailable(f"#{number} is a draft or fork")
    kinds = {a["kind"] for a in order["actions"]}
    kind = next((name for name in SUPPORTED if name in kinds), None)
    if ai and review_target(order):
        kind = "review"
    if not kind:
        raise Unavailable(f"#{number} has no confirmed compilation, formatting or test failure")
    if source_only and kinds.intersection(SUPPORTED) != {"formatting"}:
        raise Unavailable("Only Java formatting can be investigated on a fork")
    if not all(re.fullmatch("[a-f0-9]{40}", sha) for sha in (raw["headRefOid"], raw["baseRefOid"])):
        raise RuntimeError("Invalid GitHub commit ID")
    return order, raw["baseRefOid"], kind


def prepare(number, head, base, path, *, source_only=False):
    remote = f"https://github.com/{github.REPO}.git"
    for ref in (f"refs/pull/{number}/head", base):
        git(ROOT, "fetch", "--no-tags", "--no-write-fetch-head", "--no-recurse-submodules", remote, ref)
    paths = git(ROOT, "diff", "--name-only", "--no-renames", "-z", f"{base}...{head}").decode().split("\0")[:-1]
    # Gradle runs locally. Do not take a PR's version of build logic or wrapper code.
    if not paths or any(
        p.startswith(("gradle/", ".github/", "buildSrc/", "config/"))
        or Path(p).name in {"gradlew", "gradlew.bat", "gradle.properties"}
        or p.endswith((".gradle", ".gradle.kts"))
        for p in paths
    ):
        raise Unavailable(f"#{number} has an empty diff or changes build or workflow files")
    if source_only:
        if len(paths) > 20 or not all(
            re.fullmatch(r"(?:platform-sdk|hedera-node|hapi)/[\w-]+/src/\w+/java/(?:\w+/)*\w+\.java", p)
            for p in paths
        ):
            raise Unavailable("Source-only formatting requires a small Java-only diff")
        entries = git(ROOT, "ls-tree", "-z", "-l", head, "--", *paths).decode().split("\0")[:-1]
        if len(entries) != len(paths) or any(
            not entry.startswith("100644 blob ") or int(entry.split()[3]) > 1_000_000 for entry in entries
        ):
            raise Unavailable("Expected regular Java files up to 1 MB each")
    git(ROOT, "worktree", "add", "--detach", str(path), head)
    return paths


def automation_kind(order, ai=False):
    if ai and review_target(order):
        return "review"
    kinds = {action["kind"] for action in order["actions"]}
    if "conflict" in kinds or len(kinds.intersection(SUPPORTED)) != 1:
        raise Unavailable("Requires one supported failure category and no merge conflicts")
    return next(kind for kind in SUPPORTED if kind in kinds)


def jobs(order, kind):
    if kind == "review":
        return sorted(t["url"] for t in order["review_threads"] if t["url"])
    return sorted(c["url"] or c["name"] for c in order["failed_checks"] if c["category"] == kind)


def check_available(state, head, queued):
    if state.get("head_sha") == head and state["status"] != "released":
        completed = state["status"] in {"verified", "tests_passed", "tests_failed"}
        # An unattended worker should not keep creating trees for the same build failure.
        attempted = "jobs" in state and state["status"] != "claimed"
        if (queued and (completed or attempted)) or datetime.fromisoformat(state["expires_at"]) > now():
            raise Unavailable(
                f"#{state['number']} is {state['status']} by {state['owner']} in {state['worktree']}"
            )


def acquire(number, owner, minutes, expected=None, *, automatic=None, source_only=False, ai=False, recovery=None):
    try:
        expires = now() + timedelta(minutes=minutes)
    except OverflowError:
        raise ValueError("Invalid lease duration") from None
    with locked(number, simulation=bool(recovery and recovery["dry_run"])) as state:
        order, base, kind = current(number, source_only=source_only, ai=ai)
        head = order["head_sha"]
        if expected is not None and expected != head:
            raise Unavailable(f"#{number} has moved since the scan")
        if automatic and (automation_kind(order, ai) != automatic or not jobs(order, kind)):
            raise Unavailable("Failure changed since the scan")
        if ai and automation_kind(order, ai) != kind:
            raise Unavailable("Unsupported AI repair target")
        if recovery:
            from . import recovery as followup

            followup.validate(recovery, order, owner)
            if state.get("recovery", {}).get("head_sha") == head and state.get("status") != "released":
                raise Unavailable(f"Already attempted recovery for this head in {state['artifacts']}")
            if not recovery["dry_run"] and (
                state.get("publication") != recovery["publication"]
                or state.get("status") != "published"
                or state.get("owner") != owner
            ):
                raise Unavailable("Published claim was released or replaced")
        check_available(state, head, expected is not None)
        name = f"factory-{number}-{head[:8]}-{uuid4().hex[:8]}"
        path = TREES / name / github.REPO.split("/")[1]
        artifacts = OUTPUT / "runs" / name
        paths = prepare(number, head, base, path, source_only=source_only)
        state.clear()
        state.update(
            number=number,
            owner=owner,
            status="claimed",
            kind=kind,
            head_sha=head,
            base_sha=base,
            worktree=str(path),
            artifacts=str(artifacts),
            expires_at=expires.isoformat(timespec="seconds"),
            attempts=0,
            scope=paths,
            source_only=source_only,
            ai=ai,
        )
        if recovery:
            state["recovery"] = recovery
        if automatic or ai:
            state["jobs"] = jobs(order, kind)
        state["target"] = {key: order.get(key) for key in ("head_repository", "head_branch", "base")}
        if kind == "review":
            state["threads"] = order["review_threads"]
        artifacts.mkdir(parents=True, mode=0o700)
        save_json(artifacts / "order.json", order)
        return state


def claim(number, owner, minutes, queue, ai=False):
    if number:
        return acquire(number, owner, minutes, ai=ai)
    if not queue.is_file():
        raise RuntimeError("Run ./factory scan first or specify a PR number")
    data = json.loads(queue.read_text())
    if not isinstance(data, dict) or data.get("repository") != github.REPO or data.get("schema_version") != 1:
        raise RuntimeError("Unexpected queue format or repository")
    if not isinstance(data.get("queue"), list):
        raise RuntimeError("Missing queue entries")
    for item in data["queue"]:
        try:
            candidate = int(item["number"])
            expected = item["head_sha"]
            supported = any(a["kind"] in SUPPORTED for a in item["actions"]) or (ai and review_target(item))
            skip = item["draft"] or item["fork"] or not supported
        except (KeyError, ValueError, TypeError):
            raise RuntimeError("Invalid work order in queue") from None
        if skip:
            continue
        if candidate < 1 or not isinstance(expected, str) or not re.fullmatch("[a-f0-9]{40}", expected):
            raise RuntimeError("Invalid PR number or head in queue")
        try:
            return acquire(candidate, owner, minutes, expected, ai=ai)
        except (Unavailable, github.NotOpen):
            continue
    raise Unavailable("No available compilation, formatting or test work in this snapshot")


def check_owner(state, number, owner, *, allow_expired=False):
    if not state or state["status"] == "released":
        raise Unavailable(f"Run ./factory claim {number} first")
    if state.get("number") != number:
        raise Unavailable(f"Claim does not match #{number}")
    if state["owner"] != owner:
        raise Unavailable(f"#{number} is held by {state['owner']}")
    if not allow_expired and datetime.fromisoformat(state["expires_at"]) <= now():
        raise Unavailable(f"Claim expired for #{number}")


@contextmanager
def owned(number, owner, expected_run=None, *, simulation=False):
    with locked(number, simulation=simulation) as state:
        check_owner(state, number, owner)
        if expected_run and state["artifacts"] != expected_run:
            raise Unavailable("Claim was replaced between stages")
        yield state


def release(number, owner, *, simulation=False):
    with locked(number, simulation=simulation) as state:
        check_owner(state, number, owner, allow_expired=True)
        state.pop("human_decision", None)
        state["status"] = "released"
        return state


def check_live(state):
    ai = state.get("ai", False)
    order, _, kind = current(state["number"], source_only=state.get("source_only", False), ai=ai)
    check_owner(state, state["number"], state["owner"])
    if order["head_sha"] != state["head_sha"] or kind != state["kind"]:
        raise Unavailable("PR head or failure changed. Refresh the claim before continuing.")
    if state.get("recovery"):
        from . import recovery

        recovery.validate(state["recovery"], order, state["owner"])
    if kind == "review" and order["review_threads"] != state.get("threads"):
        raise Unavailable("Review threads changed. Refresh the claim before continuing.")
    if "jobs" in state and (automation_kind(order, ai) != kind or jobs(order, kind) != state["jobs"]):
        raise Unavailable("CI jobs changed. Refresh the claim before continuing.")
    return order
