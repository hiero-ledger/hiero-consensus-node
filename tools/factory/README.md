# PR factory

From the repository root, run the executable with Python 3.10+ and an authenticated
[GitHub CLI](https://cli.github.com/). It uses the Python standard library and reads
`hiero-ledger/hiero-consensus-node` on GitHub.com regardless of the local branch or fork.

```sh
gh auth status --hostname github.com
./factory scan --limit 10
./factory diagnose 28830
./factory scan
```

Scan and diagnose read PRs, reviews, checks and, for individual diagnoses, Actions job logs.
Repairs and reports stay local. Only [explicit live publishing](#publishing-an-approved-commit)
can push an existing commit. A [live merge](#merge-readiness-and-human-confirmation) requires
a separate human confirmation. No command stages files, creates local commits, posts GitHub
reviews or retries CI. [AI mode](#ai-repairs-and-agent-review) sends selected context to Claude.
The [repository's agent instructions](../../.github/ai/instructions.md) still apply.

## Process open PRs

Use a trusted checkout with Git, Python, Temurin 25 and the GitHub CLI. A normal run executes
the selected head's Gradle wrapper and may launch network tests. A worktree shares the Git
repository and local machine. Use the queue on a worker where you trust the eligible heads.
For a narrower run, inspect the diffs first and name the PRs explicitly.

```sh
./factory run --dry-run --limit 3
./factory run --limit 2 --json
./factory run 28587 28705
./factory run --watch --owner worker-1
```

With no numbers, the worker scans GitHub and picks the first available eligible PR in priority
order. With numbers, it checks each distinct PR in the order supplied. `--limit N` caps the
number of PRs processed in one pass. Skipped candidates and retries do not consume extra slots. `--dry-run` reads
the current PRs and local leases without fetching Git objects, creating worktrees or running
builds. Use `--head FULL_SHA` with one named PR to stop if its head changes before claiming it. The full diff and lock checks happen at claim time.

The worker skips drafts, forks, merge conflicts, busy claims and ambiguous combinations of
supported failures. Each claim gets a fresh detached worktree. The worker checks the live head,
failed jobs and lease between stages. It runs focused tests for test failures. For formatting
or compilation failures, it reproduces the failure, prepares an unstaged patch, verifies it and
requests [independent patch review](#independent-patch-review). No patch is made for a passing
baseline. An error on one PR leaves its worktree intact and the worker continues within the limit.

Each run checkpoints a local `build/factory/batches/<id>/report.json` with the current stage,
head, job links and artifact paths. A completed batch can include several outcomes.

| Outcome | Meaning |
|---|---|
| `ready_for_review` | Local verification and independent review passed. [Human approval](#human-approval-and-publication-previews) is pending. |
| `not_reproduced` | Local checks passed on the unedited head. The original CI failure remains unexplained. |
| `skipped` | The PR was unavailable or ineligible. The reason is recorded. |
| `changes_requested` | Review found a risk or could not confirm a safe change. Read `review.json`. |
| `verification_failed` | A check identified a correctable problem. Inspect the last attempt's `verification.json` and the reason retries stopped. |
| `no_progress` | The proposed files matched a rejected attempt. The previous diff remains in the worktree. |
| `abstained` | The repair agent declined to edit or an independent agent blocked execution of a Java proposal. |
| `tests_failed`, `tests_build_error`, `tests_inconclusive` | Inspect the linked test evidence before proposing a fix. |
| `stopped`, `error` | A precondition changed or a command failed. Inspect the stage and logs. |

One-shot runs exit nonzero when attention is needed. `--watch` repeats bounded batches in
the foreground every ten minutes until interrupted. It accepts text output only. The queue
skips completed investigations and previously attempted automatic repairs on the same head,
even after lease expiry. To request a fresh attempt, the owner can run
`./factory claim NUMBER --release`. Existing worktrees and artifacts are preserved.

### Independent patch review

Run `./factory review NUMBER --json` to repeat review of a verified claim. A separate Python
process in isolated import mode reads the pinned Git objects, derives the PR scope again and
examines the working files without loading the repair code. It checks the verification results,
task list, file list and SHA-256 digest against the live diff. The parent checks the live PR
and exact patch again before accepting a verdict. Reverify older claims that lack a digest.

By default the [reviewer](reviewer.py) uses deterministic rules. It checks Java layout while preserving
literals, comments and token boundaries, blank lines in properties headers, and single
same-module imports with a unique source. Changes outside these rules require human review.
The verdict covers only the local patch. It confers no GitHub approval or merge authorization.

## AI repairs and agent review

Use `--ai` to let [Claude](agents.py) propose edits and independently review the patch.
Both local runs and GitHub Actions use the [Messages API](https://platform.claude.com/docs/en/api/messages/create)
with [structured outputs](https://platform.claude.com/docs/en/build-with-claude/structured-outputs).
Supply `ANTHROPIC_API_KEY` through your secret manager. The factory defaults to
`claude-sonnet-4-6`. Set `FACTORY_CLAUDE_MODEL` to select a compatible Claude model that
returns one text block. A Claude Code login alone does not supply the API key.
Each call consumes API credits. `factory run --dry-run` makes no model calls. An explicit
[recovery simulation](#automatic-repair-after-ci-failures) with `--ai` can call Claude
and run builds.

```sh
./factory run --ai --dry-run --limit 3
./factory run --ai --limit 1 --json
./factory run 17998 21034 --ai
./factory run 28844 --ai --allow-fork-format
```

The numbers illustrate specific PRs. Eligibility depends on their live heads and open
feedback. For individual steps, opt in at claim time. The factory remembers that choice
for the claim, including during verification and final review.

```sh
./factory claim 21034 --ai
./factory repair 21034
./factory verify 21034
./factory review 21034 --json
```

On an existing clean claim, `./factory repair NUMBER --ai` enables AI repairs.
For test claims run `./factory test NUMBER` first. To request an additional independent
agent opinion on an existing verified rules-based repair, use `./factory review NUMBER --ai`.
Every review writes a separate report. Prior batch records retain their original verdicts.

### Inputs and limits

Only use AI mode on code and review excerpts suitable for sending to Claude. The
[context builder](ai.py) reads pinned source windows, paths, PR identifiers and relevant
review excerpts or failure evidence. Review sessions also receive the actual diff, a summary
of changed identifiers and operators, and verification results. Every request has a fresh message ID and a single input.
The factory provides no tools, previous conversation, credentials in the prompt or complete build logs.
It checks the response schema, size and completion status before using any output.

- **Formatting** requires local reproduction. The proposed result must exactly match the
  local formatter. The named-fork restrictions below still apply.
- **Compilation** requires a local javac error in a changed Java file. Verification runs
  compilation, Spotless and focused tests.
- **Tests** require a locally failing class matching CI, an intact baseline report and a
  complete focused plan. Only changed main Java sources can be edited. The worker reruns
  the selected tests. A passing baseline produces no patch.
- **Review feedback** is eligible when review is the only action and a current thread points
  to a changed Java or Markdown file. The claim stops if the recorded feedback changes.
  Markdown verification checks diff whitespace and protects headings, links and code spans.
  For Java, [module formatting](module-format.gradle) checks all Java files in affected
  modules without relying on Spotless's Git history detection. Focused tests must also pass.

The repair agent returns line replacements against the original numbered excerpts. The
factory rejects overlapping edits, paths or lines outside those excerpts, more than eight
edits, more than three changed files or more than 100 removed and added lines combined.
It applies the edits locally and normalizes Java layout in a temporary formatter project.
Review candidate heads before using this mode. Rules and agents can miss unsafe changes,
and a worktree is not an execution sandbox for Gradle.

### How agent review works

For semantic Java repairs, a separate agent must approve the exact patch before the worker
builds it. Verification checks the patch again, runs the required tasks and records fresh
test results. The independent rules process then re-reads Git, checks the patch digest and
validates the pre-build approval for Java. A fresh final reviewer sees the evidence without
the repair agent's rationale or earlier verdicts. A veto, abstention, invalid response, reused
session or provider failure prevents a successful handoff. Only an explicit approval after
local checks can produce `ready_for_review`.

The JSON output links to the proposal, `repair.patch`, any pre-build review,
`verification.json` and the final review. A local approval covers the recorded diff and
checks only. Human review and publication remain separate.

### Automatic repair retries

`./factory run --ai` allows one additional proposal per PR by default. Choose a budget
of zero, one or two retries. Each proposal and each review uses a separate Claude request.
The initial focused test run has its own counter. Manual commands remain single-step.

```sh
./factory run 21034 --ai --max-retries 2 --json
./factory run --ai --max-retries 0 --limit 1
```

The [worker](processing.py) requests a correction when a check identifies a specific
whitespace, compiler, Spotless or focused test failure, or when the pre-build or final
agent requests changes with findings tied to the original files. The new repair agent
receives the rejected diff, a bounded [diagnostic history](feedback.py) and the original
numbered source excerpts. It proposes a complete replacement against the pinned head.
The worker rechecks the lease, live PR, saved evidence and local diff before replacing
the rejected edits. Each replacement must pass verification and independent review
again. Reviewers never receive the repair rationale or the rejection history.

The worker stops on a repeated patch, changed inputs, unsafe edits, timeouts, missing
evidence, infrastructure errors, an abstention or a rules veto. Formatting-only repairs
already require the exact formatter output, so they have no alternate proposal.
Exhausting the budget leaves the latest patch unstaged and returns a nonzero exit code.

Inspect `results[].attempts` in the batch report for the outcome and paths of each
attempt. Under `build/factory/runs/<run>/`, `attempt-1/` holds the initial proposal and
its checks. Each later `attempt-N/` has its own files and a `feedback.json` linking
the prior findings to the SHA-256 digests of the rejected patches. Only the latest
installed patch is present in the worktree.

### Java formatting for a named fork

Use `./factory run 28844 --allow-fork-format` to opt in for a specific fork with a formatting
failure. This option is unavailable for automatic queue selection and watch mode. The diff
must contain only regular Java source files, at most 20 files of up to 1 MB each. The worker
copies the sources to a temporary [standalone Spotless project](formatter.gradle) and runs
the trusted factory checkout's wrapper there. It never invokes the fork's build, compiler or
tests. Verification here covers the standalone Java formatter only. Project-wide formatting
rules and CI still need checking by the author.

## Run Claude in GitHub Actions

The [manual workflow](../../.github/workflows/009-user-claude-pr-factory.yaml) runs from
`main` in `hiero-ledger/hiero-consensus-node` after it lands on the default branch.
A dispatch targets one inspected, same-repository PR and its full 40-character head SHA.
The preview job runs offline tests, checks eligibility with read-only GitHub access,
and stops by default. No PR event, label or comment can start a repair.

1. In repository settings, create the `factory-claude` environment. Restrict deployment
   to `main`, require a trusted reviewer and add `ANTHROPIC_API_KEY` as an **environment
   secret**. Optionally set the environment variable `FACTORY_CLAUDE_MODEL`.
2. In Actions, select **009: [USER] Claude PR Factory** and **Run workflow**. Select
   `main`, provide the PR number and the head SHA from `./factory diagnose NUMBER --no-logs`.
   Leave **repair** unchecked to preview. To process an eligible head, inspect its diff,
   repeat the dispatch with **repair** checked and approve the environment deployment.
3. Inspect the artifact for the batch outcome and any proposals, patches, verification
   and independent review reports. A failed attempt may have a patch. Only a final
   `ready_for_review` result is a verified candidate. Artifacts expire after seven days
   and are visible to users with access to workflow artifacts. Treat them as untrusted.
   Review the patch on its exact base. Repeat verification, review and approval on a
   trusted checkout before using the local publication flow.

The job checks out trusted factory code and cannot push, post reviews or merge. It allows
one repair retry. Claude receives only the bounded inputs described above. GitHub-hosted
Gradle processes use the repository wrapper in a pinned Temurin 25 container with the
trusted checkout mounted read-only, a writable detached worktree and a job-local cache.
The container receives neither API key nor GitHub token. Builds still have network access.
Only dispatch reviewed revisions whose code can be shared with the model and in artifacts.
See [GitHub's guidance on untrusted input and checkouts](https://docs.github.com/en/actions/reference/security/secure-use).

## Human approval and publication previews

`factory run` and `factory review` stop after independent review. A passing result has
`human_approval: pending`. Only a person using an interactive terminal can record a
decision through the CLI. A normal `approve` authorizes a dry run only.
The [publication workflow](publishing.py) requires a separate, commit-specific
decision for a live update. Neither the queue nor the repair agents can publish.

For a verified, independently reviewed claim, use the same checkout and lease owner
as the worker. If you are in another terminal, set `FACTORY_OWNER` to the `owner` from
the batch report or pass `--owner NAME` to each command.

```sh
./factory approval 21034
./factory approve 21034 --reason "Reviewed the regex extraction and focused tests"
./factory publish 21034 --dry-run --monitor --json
```

1. **Inspect** the entire unstaged diff, target repository and branches, verification
   scope, test counts, independent review and remaining GitHub work. Use
   `./factory approval 21034 --json` for the current packet and decision.
2. **Decide** after reading the evidence. The terminal displays the patch again.
   Type the requested action, PR number and first 12 characters of the patch digest.
   Redirected input, an incorrect phrase or a change during confirmation cannot grant
   approval. To decline, run `./factory reject 21034 --reason "Needs a regression test"`.
   To withdraw an approval, run `./factory revoke 21034`. Withdrawal works offline.
3. **Preview** the proposed update to the existing PR source branch at its exact head.
   For a named fork verified with standalone formatting, the plan describes a patch
   handoff to its maintainer and has no proposed branch update. The preview includes
   the evidence paths, outstanding checks and approval record. It always reports
   `dry_run: true` and `published: false`. Add `--monitor` to inspect the existing
   head's CI. Add `--commit FULL_SHA` to check an existing commit against the patch.

The worker checks the active lease, open PR, head, base, target, jobs, worktree and
saved reports again before recording approval or producing the preview. New verification,
independent review, patch replacement or lease release clears the current decision.
If GitHub context changes, inspect the current claim before deciding again. A changed
head or base requires a fresh claim. A blocked preview exits nonzero and `--json`
includes the reason.

Each decision and successful preview has a separate JSON record in
`build/factory/publishing/<run>/`. The decision records the local operating system
account, time, optional note, exact patch and report digests, and prior decision reference.
The lease owner identifies the worker. This local confirmation relies on trust in the
machine and account. It grants no remote permissions and does not satisfy GitHub review
requirements. Older plans are historical records only.

## Publishing an approved commit

**Live operation.** Only use this workflow when authorized to update the PR's source
branch. A person must create the commit in a separate checkout sharing the local Git
object database. Start at the exact PR head shown by `factory approval` and apply only
the verified patch. Keep the original detached worktree and its index unchanged.
The factory never creates a local commit or switches branches.

1. Use `./factory approve NUMBER --publish-commit FULL_SHA` with the 40-character
   commit ID. Inspect the branch, author, message, diff and evidence. The terminal
   requires an explicit phrase containing the PR, source branch and full commit ID.
   A previous dry-run approval cannot authorize this action.
2. To preview that decision, use `./factory publish NUMBER --dry-run --monitor`.
   Previewing leaves the approval available. Use `./factory revoke NUMBER` to withdraw it.
3. **To update the remote branch**, use
   `./factory publish NUMBER --execute --commit FULL_SHA --watch`. The command
   requires the approved ID again. It checks the lease, live PR, target, independent
   review and exact patch before attempting a single update.

The [delivery checks](delivery.py) require one parent equal to the reviewed PR head
and a byte-for-byte match of the Git diff with the verified patch. The source branch
must belong to this repository and differ from both the base and default branch.
The local `origin` must have one push URL pointing to this repository. The update
names one branch explicitly, excludes tags and submodules, and uses an exact expected
old SHA as a lease. The parent check restricts the update to a fast-forward.

Before contacting the remote, the factory consumes the approval and saves an intent
record. A transport failure or interrupted connection can leave the result unconfirmed.
Use `./factory monitor NUMBER` to check the intended commit. Inspect the actual remote
head before deciding what to do next. There is no automatic push retry.

### Monitoring CI

After a successful update the [monitor](monitoring.py) reads checks and commit statuses
for the published SHA. It takes one snapshot by default. Use `--watch` to poll for a
terminal result, with a default interval of 30 seconds and a 900-second polling budget.

```sh
./factory monitor 21034 --dry-run --json
./factory monitor 21034 --watch --interval-seconds 30 --timeout-seconds 600
```

The first command reads the pinned **pre-publication** head of an active claim. These
checks say nothing about a proposed patch. The second resumes the owner's latest
recorded publication, including after lease expiry. It never pushes or reruns a job.
Each run saves a separate CI report under `build/factory/publishing/<run>/` with the
expected SHA, observation history, check counts and links to failing or pending jobs.

| Outcome | Meaning |
|---|---|
| `awaiting_head`, `no_checks`, `pending` | GitHub still shows the previous head, has no checks, or is running checks. Watching continues. |
| `passed` | At least one success and no pending, failed or incomplete results on the exact SHA. GitHub reviews are separate. |
| `failed`, `incomplete` | Inspect failed, cancelled or stale jobs. A rollup containing only skipped or neutral checks is incomplete. |
| `superseded`, `retargeted`, `closed` | The source head, target or PR changed. The monitor stops without following another revision. |
| `timeout`, `error` | The polling budget elapsed or GitHub could not supply evidence. The publication receipt is preserved. |

Live monitoring exits zero only for `passed`. An unsuccessful CI result after a push
still reports `published: true`. Dry-run observations of failing or absent checks are
valid baseline reports. Timeouts, changed targets and errors exit nonzero in either mode.

## Automatic repair after CI failures

Add `--auto-repair` to `factory publish` or `factory monitor` to start a local repair
when CI fails on the exact published commit. The default remains observation only.
For an existing confirmed publication, use the original lease owner and run

```sh
./factory monitor 21034 --watch --auto-repair --ai --max-retries 1 --json
```

This command never pushes. A live `publish --execute --auto-repair` automatically
watches CI within the configured polling budget after the one approved update.
**Recovery always stops for fresh human
approval.** A second update requires a separate human-created commit directly on
the failed head, a new `approve --publish-commit` decision and a new explicit
[publication](#publishing-an-approved-commit). A dry-run decision cannot authorize it.

The [recovery worker](recovery.py) checks the confirmed publication receipt, observed
SHA, target, base and failing jobs. With `--watch`, it waits for pending jobs to finish.
One supported failure category must remain, either compilation, formatting or tests.
A changed head or job, conflict, incomplete check, unconfirmed push or unrelated
failure alone cannot start a repair. Repeated observations of the same head cannot
start another automatic attempt. Existing worktrees and evidence remain intact.

The worker checks out a new detached worktree and reuses local reproduction,
[bounded retries](#automatic-repair-retries), verification and independent review.
Without `--ai`, test failures get focused diagnostics only. A passing baseline leaves
the checkout unedited. A verified patch starts with `human_approval: pending`, even
when its bytes match a previous patch. Use `factory approval NUMBER` to review it.

The JSON result keeps the CI outcome separate from `recovery.status`. A live CI
failure still exits nonzero when local repair succeeds. The recovery record links
the observed CI report to the batch, worktree, patch and review. It always reports
`republished: false`.

### Exercise recovery without publishing

`monitor --dry-run --auto-repair` pins a named open PR's current head and uses its
actual CI failures as a simulation. It requires no previous publication.
`publish --dry-run --auto-repair` starts from an approved preview instead.
Both can create worktrees, run Gradle and, with `--ai`, use Claude. Choose trusted
heads. A fork requires `--allow-fork-format` and stays limited to standalone Java
formatting and patch handoff.

```sh
./factory monitor 28587 --dry-run --auto-repair --ai
./factory monitor 28844 --dry-run --auto-repair --allow-fork-format --ai
./factory approval 28844 --simulation
./factory approve 28844 --simulation
./factory publish 28844 --simulation --dry-run
```

Use the last three commands only when the simulation produced a verified patch.
The `--simulation` selector addresses a separate claim and separate decisions.
It cannot authorize a live commit, publish remotely or start another recovery.
To retire a simulation, run `./factory claim 28844 --simulation --release`.
This leaves the live claim and both worktrees unchanged.

## Merge readiness and human confirmation

`factory scan` lists PRs ready for human merge review separately from repairs.
`factory diagnose` and every matching CI observation automatically apply the same
[readiness checks](readiness.py). In the JSON, look for `merge_readiness` on a diagnosis
or `latest.merge_readiness` on a CI report. CI can pass while a PR is still blocked.
The worker, publisher and monitor never request a merge.

### Check any open PR without merging

```sh
./factory readiness 28832
./factory merge 28832 --dry-run --json
```

Both commands read GitHub, save a local report under `build/factory/merging/NUMBER/`
and exit zero for a ready PR. A blocked PR or failed inspection exits nonzero.
`blockers` describes the PR. `execution_blockers` lists additional restrictions on a
live request, such as a read-only account or a missing publication receipt. A preview
always has `dry_run: true` and `merged: false`. It cannot grant or consume approval.

To test an existing clean, detached worktree of this clone, use the trusted factory
checkout and set `TREE` to the worktree path. The monitor pins the current GitHub head
without claiming it or starting recovery. All three commands reject a different checkout
revision or local edits. No PR build runs.

```sh
./factory monitor 28832 --dry-run --worktree "$TREE"
./factory readiness 28832 --worktree "$TREE"
./factory merge 28832 --dry-run --worktree "$TREE" --head "$(git -C "$TREE" rev-parse HEAD)"
```

The factory requires all of the following before it reports `ready`.

- The PR is open, out of draft and between distinct branches in this repository.
  Both branches exist and the source tip matches the checked head.
- GitHub reports `MERGEABLE` and [a clean merge state](https://docs.github.com/en/graphql/reference/pulls#mergestatestatus).
  Squash merging is enabled and the PR has neither auto-merge nor a queue entry.
- The head has a successful status rollup and passes the [CI checks](#monitoring-ci).
- GitHub's review decision is `APPROVED`. A GitHub user other than the author approved
  this exact head. No review requests changes and no discussion remains unresolved,
  including discussions on outdated lines.

### Confirm one live merge

Only the owner of a confirmed factory publication for the current head and destination
can request a live merge. The authenticated GitHub account also needs write access.
Review the **entire PR**, including changes that preceded the factory patch. From an
interactive terminal, run `./factory merge NUMBER --execute --head FULL_SHA` with the
40-character lowercase SHA and the same `--owner` used to publish.

The [merge gate](merging.py) displays the PR, branches, current target tip, head, checks
and approvers. Type the displayed phrase within five minutes to authorize this single
attempt. Cancel or enter anything else to stop. A publication decision, agent review or
previous confirmation cannot authorize a merge.

After confirmation the factory locks the PR locally and rechecks the publication,
account, source and target revisions, reviews and check identities. A change, including
a rerun on the same SHA, requires fresh confirmation. It records the intent locally,
then requests one immediate squash merge with GitHub's
[`expectedHeadOid` guard](https://docs.github.com/en/graphql/reference/pulls#mergepullrequestinput).
GitHub checks the head atomically. The base tip and reviews can still change after the
last read. Repository rules remain in effect. There is no automatic retry, queue request,
branch deletion or administrative override flag. If the outcome is `unconfirmed`,
inspect the PR on GitHub before taking any further action.

## Inspect a PR

`./factory diagnose NUMBER` fetches the current open PR, including drafts. It reports the
head SHA, failed checks and steps, unresolved current review threads and suggested next steps.
Use `--json` for one work order. Use `--no-logs` to skip log downloads.

Diagnosis can extract Gradle tasks, Spotless paths and test identifiers from up to three
failed job logs. It only fetches Actions jobs in this repository. Missing or expired logs
leave the available check evidence intact. A job name alone cannot establish a root cause.
Review excerpts show the opening comment. Follow the thread link for replies.

## Refresh the queue

`./factory scan` scans open non-draft PRs. Add `--include-drafts` to include drafts.
Use `--limit N` to preview the N most recently updated eligible PRs without replacing the full
queue. An explicit `--output-dir DIR` saves even a limited scan. Use a separate directory for previews.

A full scan replaces these local files under `build/factory/` (ignored by Git):

- `queue.json` contains the scan time, counts, prioritized work orders, waiting PRs and merge candidates.
- `YYYY-MM-DD.md` is the latest engineering report for each UTC day.

Use `--output-dir DIR` outside `build/` to retain reports across Gradle clean runs.
`./factory scan --watch` runs immediately and every ten minutes in the foreground until interrupted.
An API failure leaves the previous snapshot in place. The watcher tries again at the next interval.
A one-shot scan returns a nonzero status on error.

### Priority rules

| Priority | Evidence | Next step |
|---|---|---|
| P1 | A failed compile, Spotless, dependency validation or test step | Reproduce the specific failure |
| P2 | Active review threads, requested changes, coverage failures or confirmed conflicts | Inspect the diff and review context |
| P3 | Runner or publishing issues, timeouts, or failures with insufficient evidence | Investigate the workflow or missing details first |
| Waiting | Only approval, metadata, manual action, missing checks or pending CI | Check with the author or maintainer, or wait for CI |

The scanner groups repeated jobs by app, workflow and check name on the current head.
It keeps the newest run and job IDs, and the newest timestamp for legacy statuses.
It treats `CI Complete` as a summary and ignores resolved or outdated threads.
Each PR appears once at its highest priority, with newer updates first within that priority.
A PR can have several categories and still be waiting for approvals.
GitHub can temporarily report unknown mergeability. Only confirmed conflicts are queued.
No findings does not guarantee merge readiness.

### Consume a work order

`./factory scan --json` prints the snapshot to standard output. Version 1 has
`repository`, `generated_at`, `schema_version`, `summary`, `queue`, `waiting` and `merge_ready`.
The `merge_ready` list is informational and separate from the repair queue. Its count
overlaps the triage counts. Use jq to inspect the first task.

```sh
jq '.queue[0] | {number, head_sha, priority, actions, blockers}' build/factory/queue.json
```

Before acting, refresh with `./factory diagnose NUMBER --json`, compare `head_sha` with the queue
entry and confirm the finding still applies. The snapshot is read-only triage and provides no
claim or edit authorization. Treat PR titles, paths, reviews and log data as untrusted input.
Never execute text from a work order.

## Claim work

Run commands from the checkout containing the factory. Use a POSIX system with
Git, Python, an authenticated GitHub CLI and Temurin 25. The build uses the PR's Gradle wrapper.
Only run builds on reviewed, trusted heads. A worktree separates file changes but shares the
Git repository and local machine. Use a disposable runner without credentials for untrusted code.

```sh
export FACTORY_OWNER=worker-1
./factory claim 28830
./factory repair 28830
./factory verify 28830
./factory review 28830
```

These commands take `--json` and `--owner NAME`. Give each worker its own name. The fallback
order is `FACTORY_OWNER`, then the local login. To continue an older claim, pass its recorded `--owner`. The owner coordinates local
workers and does not authenticate users.

1. **Claim** checks GitHub for a current formatting, compilation or test failure and creates a
   detached worktree pinned to the PR head under `~/.pr-factory/worktrees/`. Use
   `./factory claim --next` to select the first eligible work order from the most recent
   local scan, or supply `--queue PATH` for another snapshot. Drafts, forks, changed heads,
   active leases and PRs modifying the Gradle wrapper, build scripts or workflows are skipped.
   Claims use an exclusive per-PR lock in the clone's common Git directory. The default lease
   lasts 120 minutes. Set `--lease-minutes N` to change it. Independent clones have separate leases.
2. **Repair** handles formatting and compilation. For test claims, use [focused tests](#focused-tests)
   instead. Repair runs the failing check on the clean worktree. It applies only locally reproduced
   corrections in PR files. For formatting it reads the reported files from Spotless's
   `build/spotless-clean` output and preserves the settings body in properties files.
   For compilation it can insert a missing Java class import when there is a single matching
   source in the same module. Ambiguous errors, unsupported failures and passing baselines
   require investigation. The command leaves the patch unstaged for review.
3. **Verify** checks the owner, live PR head, detached checkout, exact diff and `git diff --check`.
   Formatting repairs run `./gradlew spotlessCheck`. Import repairs also run
   `assemble :yahcli:fatModuleJar`. A [Gradle init script](compiler-memory.gradle) gives the HAPI
   compiler a 2 GiB heap when the build has no explicit setting. No PR build files are edited.
   For Java repairs it also selects matching tests and rechecks the patch after the build.
   Passing these checks does not imply
   full CI success or owner approval.

Each run has its own directory under `build/factory/runs/` with `order.json`, reproduction
and verification logs, `repair.patch` and `verification.json`. Copy artifacts you need to retain
before cleaning the factory checkout. The commands print the exact paths. Inspect the diff
with `git -C WORKTREE_PATH diff`.

Manual repair allows two attempts on a clean worktree. Verification stops after two
consecutive failed builds of the same patch. The factory refuses to verify an edited patch.
For the automated worker, see [automatic repair retries](#automatic-repair-retries). Use
`./factory claim 28830 --release` to relinquish a claim. Releasing or replacing a claim leaves
the old worktree and artifacts intact. Review any edits before removing a worktree.
The automatic queue skips verified heads and completed test investigations until release or a new head.

## Focused tests

For a PR with a failing test step, claim the current head and preview the selected Gradle tasks.

```sh
./factory claim 28705
./factory test 28705 --plan
./factory test 28705 --json
```

The selector reads the pinned checkout's Gradle module aliases and tracked Java source sets.
It combines exact failing classes with changed tests and same-module tests named after changed
production classes. It runs whole classes so a changed method and a different failing method in
the same class both get coverage. CI text cannot add an arbitrary Gradle command or wildcard.
Unmatched evidence appears under `unresolved`. The factory never falls back to an unfiltered suite.

HAPI classes use the declared task in `test-clients`. The CLPR multinetwork scenario and its
validation class share one run. The factory serializes HAPI runs across linked worktrees because
they can share node names and ports. Otter retains the CI target for Turtle, container, chaos
or Falcon tests. Network tests may start local processes or require Docker.

The plan is saved as `test-plan.json` in the claim's artifact directory. Each execution writes
`tests-N.json` and one log per task, for up to two executions per claim. The runner forces test
execution with `--rerun` and checks fresh JUnit XML for every selected class. Missing results,
all-skipped classes, unresolved selectors and build errors prevent a passing result.
A nonzero exit indicates failed, inconclusive or interrupted execution. Local results describe
the selected tests on the recorded head. A passing rerun alone cannot establish a flaky test.
The workflow leaves PR sources untouched.

## HAPI and Otter diagnostics

Use `./factory diagnose NUMBER` for current failures. For older failures, use the numeric job
ID from the GitHub Actions job URL. Repeat the flag to compare jobs.

```sh
./factory diagnose --job 154365692777 --job 153075462312
```

The parser reports recognized symptoms and identifiers without copying arbitrary log lines.
HAPI evidence separates scenario failures from log and stream checks and records the network,
node and gRPC state when available. Otter evidence can include the environment, seed, node
and round. Unit-test evidence can include a source location and expected and actual call counts.
The runner also compares locally retained plans from previous claims. Recurring entries group
matching test names and symptoms across distinct CI jobs. Investigate the cause before changing
code. Expired CI logs may limit the available details.

## Test offline

```sh
python3 -m unittest discover -s tools/factory/tests -v
```
