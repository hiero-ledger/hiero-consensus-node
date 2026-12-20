# SPDX-License-Identifier: Apache-2.0
"""Validate an existing local commit and update exactly one existing PR branch."""

import hashlib
import re
import subprocess

from . import claims, github


def commit_info(packet, commit, default_branch):
    """The operator creates the commit separately. Never stage or commit the claim worktree."""
    target = packet["target"]
    branch = target["head_branch"]
    if (
        packet["delivery"] != "pr_branch"
        or target["head_repository"] != github.REPO
        or not default_branch
        or branch in {target["base"], default_branch}
        or not branch.isprintable()
        or branch.startswith("-")
    ):
        raise RuntimeError("Only a same-repository PR source branch distinct from base and default is eligible")
    if not re.fullmatch("[0-9a-f]{40}", commit):
        raise ValueError("Use the full lowercase SHA of the human-created commit")
    claims.git(claims.ROOT, "check-ref-format", "refs/heads/" + branch)
    # Disable replacement objects for both inspection and transport. Require one
    # direct parent, so even with a compare-and-swap lease this is a fast-forward.
    metadata = claims.git(
        claims.ROOT,
        "--no-replace-objects",
        "show",
        "--no-patch",
        "--no-show-signature",
        "--no-notes",
        "--format=%H%x00%P%x00%an <%ae>%x00%B",
        commit,
        "--",
    )
    fields = metadata.decode().split("\0", 3)
    if len(fields) != 4 or fields[:2] != [commit, packet["head_sha"]]:
        raise RuntimeError("Expected a single commit directly on the reviewed PR head")
    data = claims.git(
        claims.ROOT,
        "--no-replace-objects",
        "diff",
        "--no-ext-diff",
        "--no-textconv",
        "--binary",
        packet["head_sha"],
        commit,
        "--",
    )
    if not data or hashlib.sha256(data).hexdigest() != packet["patch_sha256"]:
        raise RuntimeError("The committed diff does not match the verified patch")
    return dict(sha=commit, parent=packet["head_sha"], author=fields[2], message=fields[3].rstrip("\n"))


def check_remote():
    urls = claims.git(claims.ROOT, "remote", "get-url", "--push", "--all", "origin").decode().splitlines()
    allowed = {
        prefix + github.REPO + suffix
        for prefix in ("https://github.com/", "git@github.com:", "ssh://git@github.com/")
        for suffix in ("", ".git")
    }
    if len(urls) != 1 or urls[0] not in allowed:
        raise RuntimeError(f"Expected exactly one origin push destination for {github.REPO}")


def push(packet, commit):
    """The sole remote write. Call only after persisting the one-use approval's consumption."""
    ref = "refs/heads/" + packet["target"]["head_branch"]
    # Use the trusted checkout's normal pre-push hooks, never the PR checkout.
    result = subprocess.run(
        [
            "git",
            "--no-replace-objects",
            "-c",
            "remote.origin.mirror=false",
            "push",
            "--porcelain",
            "--no-follow-tags",
            "--recurse-submodules=no",
            "--force-with-lease=" + ref + ":" + packet["head_sha"],
            "origin",
            commit + ":" + ref,
        ],
        cwd=claims.ROOT,
        stdin=subprocess.DEVNULL,
        capture_output=True,
        timeout=180,
        env=claims.git_env(),
    )
    if result.returncode:
        raise RuntimeError(
            f"Git push exited with code {result.returncode}. Check the remote head before any further action."
        )
