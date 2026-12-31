---
name: hcn-consensus-investigation
description: Investigates a consensus-layer failure (platform-sdk) — most often a failed Otter (Turtle or Container) or Falcon test, but also an ISS, a branch, a stall, or unexpected platform status seen anywhere — and finds its root cause through a structured, gated process. Reads the consensus-layer KB first and explains everything in its terminology. Lists the facts, sweeps every topic for theories, plans discriminating experiments in the right environment, keeps a theory ledger, and only names a root cause with positive evidence and the user's review. Load this when asked to investigate, debug, diagnose or explain a consensus test failure, an Otter or Falcon failure, an ISS, a branch, or consensus not advancing.
---

# Consensus investigation

Finds the root cause of a consensus-layer failure together with a developer. The developer must be able to follow every
step of every explanation without reconstructing anything themselves. Being clear matters as much as being right.

The failure this skill exists to prevent: listing a few cursory theories, ruling one out, and declaring another the
cause — when the cause was something else. The phases, the ledger, and the hard rules below are built against that.

The skill never commits, never pushes, and never uses `gh` unless the user commands it in this session. It changes
files only when the user asks (KB drafts, experiment code) and keeps its ledger outside the repo.

## References

Read [reading-list.md](references/reading-list.md) and do the reading **before phase 1**. The others are read when
their phase needs them.

| File | Covers | Read |
|---|---|---|
| [reading-list.md](references/reading-list.md) | the KB files to read, and the authoring files to read before drafting a KB entry | first |
| [writing.md](references/writing.md) | terminology, the mechanism-chain format, the self-check before every message | first |
| [environments.md](references/environments.md) | Turtle, Falcon, Container and unit level: what each can and cannot reproduce, seeds, outputs, commands | phases 1, 3 |
| [weights-and-network-size.md](references/weights-and-network-size.md) | the weight table, and checking theories against it | phases 1, 2 |
| [theory-sweep.md](references/theory-sweep.md) | the per-topic checklist that phase 2 must cover | phase 2 |
| [kb-contributions.md](references/kb-contributions.md) | drafting SCN/HEU entries, and what to do when the KB and code disagree | phase 5 |

## Hard rules

1. **Ruling out is not confirming.** A theory becomes `supported` only with positive evidence — a reproduction, or the
   event, log line, or metric it predicts actually observed. Eliminating every other theory supports nothing.
2. **"Unknown cause" stays on the ledger** until one theory's chain explains every fact from phase 1.
3. **The harness is always a candidate.** A bug in the simulated network, the test fixtures, or the assertion itself is
   a theory in every investigation (see [theory-sweep.md](references/theory-sweep.md)).
4. **Every fact the conclusion does not explain is listed** as an open item, never dropped.
5. **Ask before expensive experiments** — any Container run, any Falcon run with more than the default repetitions, and
   anything estimated above ~10 minutes. State the estimate.
6. **Artifacts come from the user.** Ask the user to download CI artifacts and give a local path. Use `gh` only if the
   user commands it in this session.
7. **Follow [writing.md](references/writing.md) in every message**, including quick replies.

## The ledger

Create one Markdown file per investigation outside the repo, at
`~/.claude/consensus-investigations/<yyyy-mm-dd>-<short-slug>.md`, and tell the user its path. Update it at the end of
every phase and after every experiment. On resuming, read it first. It holds:

```markdown
# <test or symptom> — <date>

## Facts
<the phase 1 list, as confirmed at gate 1>

## Weight table
<from weights-and-network-size.md>

## Theories
| # | Theory | Status | Evidence |
|---|---|---|---|
| T1 | ... | open / weakened / ruled out / supported | experiment or fact IDs |
| T? | Unknown cause | open | — |

## Experiments
### E1 — <what it discriminates>
Environment, command, seed, result, which theories it moved and why.

## Open items
```

## Phase 1 — Facts

Collect only what was observed. No explanations yet.

1. Ask for the inputs if they are missing: test class and method, environment, seed, the failure output, and a local
   path to artifacts (JUnit XML, `build/<env>/<TestClass>/<method>/`). Where the seed and outputs live per environment:
   [environments.md](references/environments.md).
2. Read the test itself: node count, weight generator, network setup (latency, partitions, bottlenecks), lifecycle
   actions (restart, freeze, reconnect), and every assertion.
3. Build the weight table ([weights-and-network-size.md](references/weights-and-network-size.md)).
4. Find the **first anomaly in time**, not the assertion that reported it: the earliest log line, status change,
   round, or event that differs from a healthy run. Note node and round for each fact.
5. Mark each fact with its source (file and line, or log timestamp). A fact without a source is not a fact.

Present the facts as a numbered list (F1, F2, …) so later phases can cite them.

## Phase 2 — Theories

Sweep every topic in [theory-sweep.md](references/theory-sweep.md). For each topic, either form a theory or decide it
cannot produce the facts.

Present to the user in this order:

1. **Theories still open**, most likely first. For each:
   - one-line statement, in KB terms;
   - the mechanism chain from cause to the observed facts ([writing.md](references/writing.md#mechanism-chains)),
     citing fact IDs;
   - which facts fit it and which, if any, it does not yet explain.
2. **Ruled out** — a single short list of topic or theory names only (e.g. "quiescence, freeze"). Give the reason only
   if the user asks.

**Gate 1.** Ask the user to correct the facts and to add, remove, or re-rank theories. Do not plan experiments until
they answer. Record their changes in the ledger.

## Phase 3 — Plan

For each open theory, give:

- the **discriminating experiment** — what result would support it and what result would weaken it, chosen so the
  result separates it from the other open theories, not just tests it alone;
- the **environment** and why it can reproduce this kind of failure — check the timing caveat in
  [environments.md](references/environments.md#simulated-time-and-timing-bugs);
- the **cost**: wall time, and whether it needs code changes (a new test, a seed pin, extra logging).

Prefer cheap, positive evidence: reading artifacts already on disk, replaying captured PCES, or a pinned-seed Turtle or
Falcon rerun before a new Container run.

**Gate 2.** Ask the user which experiment to run first. Run only that one.

## Phase 4 — Experiments

For each experiment:

1. State what it will show before running it.
2. Run it (asking first per hard rule 5).
3. Report the result as facts, then the update: which theories moved, to what status, and why. New facts get new IDs.
4. Update the ledger.
5. If the result opens a theory not on the list, add it and say so.

Then return to gate 2 for the next experiment, unless one theory now has positive evidence — then go to phase 5.

## Phase 5 — Conclusion

1. Write the full chain from root cause to the failed assertion, every step tagged `(observed)` or `(reasoned)` and
   citing facts, experiments, and code ([writing.md](references/writing.md#mechanism-chains)).
2. Check it against every fact in the ledger. List any it does not explain under "Open items".
3. Name the invariant or rule it violates, if any (`INV-NNN`, `RUL-NNN`), and say whether the bug is in production code,
   the test harness, or the test's assertion.

**Gate 3.** Ask the user to review the chain before calling it the root cause. If they find a gap, return to phase 2
or 3.

After gate 3, offer — do not start unprompted — to:

- draft a fix or a regression test;
- draft a KB entry (SCN or HEU) per [kb-contributions.md](references/kb-contributions.md).
