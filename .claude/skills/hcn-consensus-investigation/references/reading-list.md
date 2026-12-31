# Reading list

The KB lives in `platform-sdk/docs/consensus-layer/`. Its vocabulary is the vocabulary of the investigation (see
[writing.md](writing.md)), so read it before forming any theory. Read the files themselves; do not skim indexes in
place of entries.

## Required before phase 1

Read all of these, in this order:

1. `glossary.md` — the controlled vocabulary.
2. `symptoms.md` — the `SYM-NNN` catalog.
3. `concepts/` — every file.
4. `architecture/overview.md`, then every file in `architecture/topics/` and `architecture/interfaces/`.
5. `invariants/` — `README.md` and every `INV-*.md`.
6. `rules/` — `README.md` and every `RUL-*.md`.
7. `scenarios/` — `README.md` and every `SCN-*.md`.
8. `heuristics/` — `README.md` and every `HEU-*.md`.
9. `decisions/` — `README.md` and every `ADR-*.md`.

Treat `status` fields as load-bearing: a `divergent` invariant is a known correctness gap; a `retired` rule no longer
holds; a `verified` scenario was reproduced.

## Look up, don't read

- `tunables.md` — grep it for a key, `TUN-NNN`, or default when a theory depends on a configured value. Confirm the
  value the failing run actually used in `settingsUsed.txt` in the node's output directory.

## Not required

- `benchmarks/` — JMH conventions.
- `delta-map/` — the proposed future design; the KB treats current code as canonical.
- `CLAUDE.md`, `LAYOUT.md`, and every `FORMAT.md` — authoring rules. Read them before drafting a KB entry
  ([kb-contributions.md](kb-contributions.md)), not before investigating.

## Subagents

If a subagent analyses theories or code, give it this reading list and [writing.md](writing.md) in its prompt and
require it to read them first. A subagent that has not read the KB drifts from its terminology, and its findings will
need translating before they reach the user.
